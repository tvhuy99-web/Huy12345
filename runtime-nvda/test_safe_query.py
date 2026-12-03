# SPDX-License-Identifier: MIT
"""Unit tests for winlator_safe_query."""

import json
import threading
import time
import unittest

from winlator_safe_query import (
    FocusToken,
    MASKED_VALUE,
    QueryBudget,
    QueryCache,
    QueryStatus,
    SafeQueryExecutor,
    Win32ControlInfo,
)


class FakeClock:
    def __init__(self, initial: float = 100.0) -> None:
        self.now = initial
        self._lock = threading.Lock()

    def __call__(self) -> float:
        with self._lock:
            return self.now

    def advance(self, seconds: float) -> float:
        with self._lock:
            self.now += seconds
            return self.now


class Win32ControlInfoTests(unittest.TestCase):
    def test_fields_and_to_dict_with_tuple_and_dict_position(self) -> None:
        info = Win32ControlInfo(
            name="Save",
            role="button",
            value=None,
            states=["focusable", "enabled"],
            position=(2, 5),
            parent_hwnd=0x1234,
            child_count=0,
            focusable=True,
            actionable=True,
            source="win32",
            protected=False,
        )
        data = info.to_dict()
        self.assertEqual(data["name"], "Save")
        self.assertEqual(data["role"], "button")
        self.assertIsNone(data["value"])
        self.assertEqual(data["states"], ["focusable", "enabled"])
        self.assertEqual(data["position"], {"index": 2, "total": 5})
        self.assertEqual(data["parent_hwnd"], 0x1234)
        self.assertEqual(data["child_count"], 0)
        self.assertTrue(data["focusable"])
        self.assertTrue(data["actionable"])
        self.assertEqual(data["source"], "win32")
        self.assertFalse(data["protected"])
        # Must be JSON serializable
        json.dumps(data)

        info_dict_pos = Win32ControlInfo(
            name="Item",
            role="listitem",
            position={"index": 1, "total": 10},
            source="uia",
        )
        self.assertEqual(info_dict_pos.to_dict()["position"], {"index": 1, "total": 10})

    def test_protected_redacts_name_and_value(self) -> None:
        secret = Win32ControlInfo(
            name="Password",
            role="edit",
            value="hunter2",
            states=["protected", "focusable"],
            parent_hwnd=100,
            focusable=True,
            actionable=True,
            source="msaa",
            protected=True,
        )
        redacted = secret.redact()
        self.assertEqual(redacted.name, MASKED_VALUE)
        self.assertEqual(redacted.value, MASKED_VALUE)
        self.assertTrue(redacted.protected)
        self.assertEqual(redacted.role, "edit")

        d_default = secret.to_dict()
        self.assertEqual(d_default["name"], MASKED_VALUE)
        self.assertEqual(d_default["value"], MASKED_VALUE)

        d_unredacted = secret.to_dict(redact_protected=False)
        self.assertEqual(d_unredacted["name"], "Password")
        self.assertEqual(d_unredacted["value"], "hunter2")

        # Non-protected control is unchanged by redact()
        public = Win32ControlInfo(name="OK", role="button", value="1", source="wfm", protected=False)
        self.assertEqual(public.redact().name, "OK")
        self.assertEqual(public.redact().value, "1")

    def test_validation_rejects_invalid_source_or_negative_children(self) -> None:
        with self.assertRaises(ValueError):
            Win32ControlInfo(source="unknown")
        with self.assertRaises(ValueError):
            Win32ControlInfo(child_count=-1)


class QueryCacheTests(unittest.TestCase):
    def test_default_ttl_and_key_isolation(self) -> None:
        clock = FakeClock()
        cache = QueryCache(clock=clock)
        self.assertAlmostEqual(cache.ttl, 0.3)

        cache.set(10, 0, 1001, "s1", "btn-ok")
        cache.set(10, 1, 1001, "s1", "btn-cancel")
        cache.set(10, 0, 1002, "s1", "other-pid")
        cache.set(10, 0, 1001, "s2", "other-session")

        self.assertEqual(cache.get(10, 0, 1001, "s1"), "btn-ok")
        self.assertEqual(cache.get(10, 1, 1001, "s1"), "btn-cancel")
        self.assertEqual(cache.get(10, 0, 1002, "s1"), "other-pid")
        self.assertEqual(cache.get(10, 0, 1001, "s2"), "other-session")

        clock.advance(0.29)
        self.assertEqual(cache.get(10, 0, 1001, "s1"), "btn-ok")

        clock.advance(0.02)
        self.assertIsNone(cache.get(10, 0, 1001, "s1"))
        self.assertEqual(len(cache), 0)

    def test_invalidates_when_hwnd_becomes_invalid(self) -> None:
        clock = FakeClock()
        valid_hwnds = {10, 20}
        cache = QueryCache(
            ttl=0.3,
            clock=clock,
            is_hwnd_valid=lambda h: h in valid_hwnds,
        )
        cache.set(10, 0, 1, "s1", "v0")
        cache.set(10, 1, 1, "s1", "v1")
        cache.set(20, 0, 1, "s1", "v2")

        self.assertEqual(cache.get(10, 0, 1, "s1"), "v0")
        valid_hwnds.remove(10)

        # Accessing hwnd 10 invalidates all entries for hwnd 10, leaving hwnd 20 intact
        self.assertIsNone(cache.get(10, 0, 1, "s1"))
        self.assertIsNone(cache.get(10, 1, 1, "s1"))
        self.assertEqual(cache.get(20, 0, 1, "s1"), "v2")

    def test_invalidates_when_foreground_or_focus_changes(self) -> None:
        clock = FakeClock()
        focus_state = [100, 101]
        cache = QueryCache(
            ttl=0.3,
            clock=clock,
            get_focus_state=lambda: (focus_state[0], focus_state[1]),
        )
        cache.set(101, 0, 1, "s1", "edit-box")
        self.assertEqual(cache.get(101, 0, 1, "s1"), "edit-box")

        # Focus changes
        focus_state[1] = 102
        self.assertIsNone(cache.get(101, 0, 1, "s1"))

        # Re-populate under new focus, then change foreground
        cache.set(102, 0, 1, "s1", "button-next")
        self.assertEqual(cache.get(102, 0, 1, "s1"), "button-next")
        focus_state[0] = 200
        self.assertIsNone(cache.get(102, 0, 1, "s1"))


class SafeQueryExecutorTests(unittest.TestCase):
    def test_defaults_and_isolated_worker_thread(self) -> None:
        caller_tid = threading.get_ident()
        init_calls = []
        with SafeQueryExecutor(worker_init=lambda: init_calls.append(threading.get_ident())) as exe:
            self.assertAlmostEqual(exe.per_query_timeout, 0.15)
            self.assertAlmostEqual(exe.total_budget, 0.5)
            res = exe.execute(lambda: threading.get_ident())
            self.assertTrue(res.ok)
            self.assertEqual(res.status, QueryStatus.OK)
            self.assertNotEqual(res.value, caller_tid)
            self.assertEqual(init_calls, [res.value])

    def test_hung_query_times_out_and_retires_worker_without_blocking(self) -> None:
        release_hung = threading.Event()
        entered_hung = threading.Event()

        def hung_call() -> str:
            entered_hung.set()
            release_hung.wait(timeout=2.0)
            return "too-late"

        with SafeQueryExecutor(per_query_timeout=0.05, total_budget=0.5) as exe:
            t0 = time.monotonic()
            res = exe.execute(hung_call)
            elapsed = time.monotonic() - t0

            self.assertTrue(entered_hung.is_set())
            self.assertLess(elapsed, 0.25)
            self.assertFalse(res.ok)
            self.assertTrue(res.timed_out)
            self.assertEqual(res.status, QueryStatus.TIMEOUT)
            self.assertIsNone(res.value)

            # Subsequent fast query must succeed on a fresh worker thread
            fast = exe.execute_or_none(lambda x: x * 2, 21)
            self.assertEqual(fast, 42)
            self.assertEqual(exe.stats()["pending"], 0)

        release_hung.set()

    def test_worker_limit_and_recovery_after_hung_provider_exits(self) -> None:
        release = threading.Event()
        exe = SafeQueryExecutor(per_query_timeout=.04, max_workers=2)
        try:
            for _ in range(2):
                self.assertEqual(exe.execute(lambda: release.wait(2)).status, QueryStatus.TIMEOUT)
            for _ in range(100):
                self.assertEqual(exe.execute(lambda: 'must not run').status, QueryStatus.RESOURCE_LIMIT)
            stats = exe.stats()
            self.assertEqual(stats['retired_workers'], 2)
            self.assertEqual(stats['peak_workers'], 2)
            self.assertEqual(stats['resource_rejections'], 100)
            release.set()
            deadline = time.monotonic()+1
            while exe.stats()['retired_workers'] and time.monotonic()<deadline:
                time.sleep(.005)
            self.assertEqual(exe.execute_or_none(lambda: 42), 42)
        finally:
            release.set()
            exe.shutdown(wait=True)

    def test_hung_worker_initialization_also_counts_towards_limit(self) -> None:
        release = threading.Event()
        exe = SafeQueryExecutor(per_query_timeout=.04, max_workers=1,
                                worker_init=lambda: release.wait(2))
        try:
            self.assertEqual(exe.execute(lambda: 1).status, QueryStatus.TIMEOUT)
            self.assertEqual(exe.execute(lambda: 2).status, QueryStatus.RESOURCE_LIMIT)
        finally:
            release.set()
            exe.shutdown(wait=True)

    def test_shutdown_releases_inflight_caller_without_waiting_for_provider(self) -> None:
        entered, release = threading.Event(), threading.Event()
        exe = SafeQueryExecutor(per_query_timeout=2)
        results = []
        caller = threading.Thread(target=lambda: results.append(exe.execute(
            lambda: (entered.set(), release.wait(2)))))
        caller.start()
        try:
            self.assertTrue(entered.wait(1))
            exe.shutdown(wait=True, timeout=.01)
            caller.join(.3)
            self.assertFalse(caller.is_alive())
            self.assertEqual(results[0].status, QueryStatus.STALE)
        finally:
            release.set()
            caller.join(1)
            exe.shutdown(wait=True)

    def test_bounded_pending_queue_max_2(self) -> None:
        worker_started = threading.Event()
        release_worker = threading.Event()
        queued_started = threading.Event()

        def blocking_first() -> str:
            worker_started.set()
            release_worker.wait(timeout=2.0)
            return "first"

        with SafeQueryExecutor(per_query_timeout=0.5, max_pending=2) as exe:
            results = []

            def run_in_bg(fn):
                results.append(exe.execute(fn, timeout=0.5))

            t0 = threading.Thread(target=run_in_bg, args=(blocking_first,))
            t0.start()
            self.assertTrue(worker_started.wait(timeout=1.0))

            # Queue 2 waiting tasks (allowed: max_pending=2)
            t1 = threading.Thread(target=run_in_bg, args=(lambda: (queued_started.set(), "q1")[1],))
            t2 = threading.Thread(target=run_in_bg, args=(lambda: "q2",))
            t1.start()
            t2.start()

            # Wait briefly until both tasks are queued
            deadline = time.monotonic() + 1.0
            while exe.stats()["pending"] < 2 and time.monotonic() < deadline:
                time.sleep(0.005)
            self.assertEqual(exe.stats()["pending"], 2)

            # 3rd waiting task must be rejected immediately as queue_full
            rejected = exe.execute(lambda: "q3", timeout=0.5)
            self.assertEqual(rejected.status, QueryStatus.QUEUE_FULL)
            self.assertIsNone(rejected.value)

            release_worker.set()
            t0.join(timeout=1.0)
            t1.join(timeout=1.0)
            t2.join(timeout=1.0)
            self.assertEqual(len(results), 3)
            self.assertTrue(all(r.ok for r in results))

    def test_focus_token_change_cancels_queued_and_discards_inflight(self) -> None:
        current_token = [FocusToken(foreground_hwnd=1, focus_hwnd=10, session="s1")]

        with SafeQueryExecutor(
            per_query_timeout=0.4,
            focus_token_provider=lambda: current_token[0],
        ) as exe:
            # 1. Already-stale token rejected immediately
            old_token = FocusToken(foreground_hwnd=1, focus_hwnd=9, session="s1")
            stale_res = exe.execute(lambda: "never", focus_token=old_token)
            self.assertEqual(stale_res.status, QueryStatus.STALE)
            self.assertIsNone(stale_res.value)

            # 2. Token changes while task is running -> result discarded
            running = threading.Event()
            proceed = threading.Event()

            def slow_query() -> str:
                running.set()
                proceed.wait(timeout=1.0)
                return "secret-from-old-focus"

            holder = []
            t = threading.Thread(
                target=lambda: holder.append(
                    exe.execute(slow_query, focus_token=current_token[0])
                )
            )
            t.start()
            self.assertTrue(running.wait(timeout=1.0))
            current_token[0] = FocusToken(foreground_hwnd=2, focus_hwnd=20, session="s1")
            proceed.set()
            t.join(timeout=1.0)

            self.assertEqual(len(holder), 1)
            self.assertEqual(holder[0].status, QueryStatus.STALE)
            self.assertIsNone(holder[0].value)

    def test_update_focus_token_cancels_pending_tasks(self) -> None:
        t1 = FocusToken(foreground_hwnd=1, focus_hwnd=10, session="s1")
        t2 = FocusToken(foreground_hwnd=1, focus_hwnd=11, session="s1")
        started = threading.Event()
        release = threading.Event()

        with SafeQueryExecutor(per_query_timeout=0.5, max_pending=2) as exe:
            exe.update_focus_token(t1)
            bg_results = []

            bg1 = threading.Thread(
                target=lambda: bg_results.append(
                    exe.execute(lambda: (started.set(), release.wait(1.0), "a")[2], focus_token=t1)
                )
            )
            bg1.start()
            self.assertTrue(started.wait(timeout=1.0))

            bg2 = threading.Thread(
                target=lambda: bg_results.append(exe.execute(lambda: "b", focus_token=t1))
            )
            bg2.start()
            deadline = time.monotonic() + 1.0
            while exe.stats()["pending"] < 1 and time.monotonic() < deadline:
                time.sleep(0.005)

            cancelled = exe.update_focus_token(t2)
            self.assertEqual(cancelled, 1)
            release.set()
            bg1.join(timeout=1.0)
            bg2.join(timeout=1.0)

            statuses = sorted(r.status for r in bg_results)
            self.assertEqual(statuses, [QueryStatus.STALE, QueryStatus.STALE])

    def test_survey_respects_total_budget(self) -> None:
        with SafeQueryExecutor(per_query_timeout=0.15, total_budget=0.08) as exe:
            def slow_item(i: int) -> int:
                time.sleep(0.03)
                return i

            results = exe.survey([1, 2, 3, 4, 5], slow_item)
            self.assertEqual(len(results), 5)
            # Early items succeed, later items hit budget_exceeded
            self.assertTrue(results[0].ok)
            self.assertEqual(results[-1].status, QueryStatus.BUDGET_EXCEEDED)
            self.assertTrue(results[-1].timed_out)
            self.assertIsNone(results[-1].value)

    def test_worker_exception_returns_error_status_and_keeps_executor_healthy(self) -> None:
        with SafeQueryExecutor() as exe:
            def boom() -> None:
                raise RuntimeError("com failure")

            err = exe.execute(boom)
            self.assertEqual(err.status, QueryStatus.ERROR)
            self.assertIsInstance(err.error, RuntimeError)
            self.assertIsNone(err.value)

            ok = exe.execute(lambda: "recovered")
            self.assertTrue(ok.ok)
            self.assertEqual(ok.value, "recovered")


if __name__ == "__main__":
    unittest.main()
