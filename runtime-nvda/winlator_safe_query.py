# SPDX-License-Identifier: MIT
"""Safe accessibility query executor, TTL cache, and canonical Win32 control model.

Provides:
- Win32ControlInfo: normalized control metadata across Win32, MSAA, UIA, and WFM.
- QueryCache: thread-safe TTL cache keyed by (hwnd, child_id, pid, session) with
  automatic invalidation on invalid hwnd or foreground/focus changes.
- SafeQueryExecutor: isolated worker-thread execution with per-query timeout,
  survey-wide total budget, bounded pending queue, and focus-token cancellation.
"""

from collections import deque
from dataclasses import dataclass, field
import threading
import time
from typing import Any, Callable, Deque, Dict, Iterable, List, Optional, Sequence, Tuple, Union


VALID_CONTROL_SOURCES = ("win32", "msaa", "uia", "wfm")
MASKED_VALUE = "***"


@dataclass
class Win32ControlInfo:
    """Canonical representation of a Win32/MSAA/UIA/WFM UI control."""

    name: str = ""
    role: str = ""
    value: Optional[str] = None
    states: List[str] = field(default_factory=list)
    position: Optional[Union[Tuple[int, int], Dict[str, int]]] = None
    parent_hwnd: Optional[int] = None
    child_count: int = 0
    focusable: bool = False
    actionable: bool = False
    source: str = "win32"
    protected: bool = False

    def __post_init__(self) -> None:
        if self.source not in VALID_CONTROL_SOURCES:
            raise ValueError(
                f"Invalid control source {self.source!r}; expected one of {VALID_CONTROL_SOURCES}"
            )
        if not isinstance(self.states, list):
            self.states = list(self.states)
        if self.child_count < 0:
            raise ValueError("child_count must be >= 0")
        self.focusable = bool(self.focusable)
        self.actionable = bool(self.actionable)
        self.protected = bool(self.protected)

    def redact(self, mask: str = MASKED_VALUE) -> "Win32ControlInfo":
        """Return a copy with name and value masked when protected=True."""
        if not self.protected:
            return Win32ControlInfo(
                name=self.name,
                role=self.role,
                value=self.value,
                states=list(self.states),
                position=self._copy_position(),
                parent_hwnd=self.parent_hwnd,
                child_count=self.child_count,
                focusable=self.focusable,
                actionable=self.actionable,
                source=self.source,
                protected=self.protected,
            )
        return Win32ControlInfo(
            name=mask if self.name else self.name,
            role=self.role,
            value=mask if self.value not in (None, "") else self.value,
            states=list(self.states),
            position=self._copy_position(),
            parent_hwnd=self.parent_hwnd,
            child_count=self.child_count,
            focusable=self.focusable,
            actionable=self.actionable,
            source=self.source,
            protected=True,
        )

    def _copy_position(self) -> Optional[Union[Tuple[int, int], Dict[str, int]]]:
        if isinstance(self.position, dict):
            return dict(self.position)
        if isinstance(self.position, (tuple, list)):
            return tuple(self.position)  # type: ignore[return-value]
        return self.position

    def _normalized_position(self) -> Optional[Dict[str, int]]:
        if self.position is None:
            return None
        if isinstance(self.position, dict):
            return {
                "index": int(self.position.get("index", 0)),
                "total": int(self.position.get("total", 0)),
            }
        if isinstance(self.position, (tuple, list)) and len(self.position) == 2:
            return {
                "index": int(self.position[0]),
                "total": int(self.position[1]),
            }
        raise ValueError(f"Invalid position format: {self.position!r}")

    def to_dict(self, redact_protected: bool = True) -> Dict[str, Any]:
        """Serialize control info to a plain dictionary, masking protected fields by default."""
        info = self.redact() if (redact_protected and self.protected) else self
        return {
            "name": info.name,
            "role": info.role,
            "value": info.value,
            "states": list(info.states),
            "position": info._normalized_position(),
            "parent_hwnd": info.parent_hwnd,
            "child_count": info.child_count,
            "focusable": info.focusable,
            "actionable": info.actionable,
            "source": info.source,
            "protected": info.protected,
        }


CacheKey = Tuple[int, int, int, Any]


@dataclass
class _CacheEntry:
    value: Any
    created_at: float
    expires_at: float
    foreground_hwnd: Optional[int]
    focus_hwnd: Optional[int]


class QueryCache:
    """Thread-safe TTL cache keyed by (hwnd, child_id, pid, session).

    Automatically invalidates entries when:
    - TTL expires (default 0.3s)
    - hwnd is no longer valid (via hwnd_valid arg or is_hwnd_valid callback)
    - foreground_hwnd or focus_hwnd has changed since the entry was stored
    """

    def __init__(
        self,
        ttl: float = 0.3,
        max_entries: int = 256,
        clock: Callable[[], float] = time.monotonic,
        is_hwnd_valid: Optional[Callable[[int], bool]] = None,
        get_focus_state: Optional[Callable[[], Tuple[Optional[int], Optional[int]]]] = None,
    ) -> None:
        if ttl <= 0:
            raise ValueError("ttl must be > 0")
        if max_entries <= 0:
            raise ValueError("max_entries must be > 0")
        self.ttl = float(ttl)
        self.max_entries = int(max_entries)
        self._clock = clock
        self._is_hwnd_valid = is_hwnd_valid
        self._get_focus_state = get_focus_state
        self._lock = threading.RLock()
        self._entries: Dict[CacheKey, _CacheEntry] = {}

    @staticmethod
    def make_key(hwnd: int, child_id: int = 0, pid: int = 0, session: Any = None) -> CacheKey:
        return (int(hwnd), int(child_id), int(pid), session)

    def _current_focus_state(
        self,
        foreground_hwnd: Optional[int],
        focus_hwnd: Optional[int],
    ) -> Tuple[Optional[int], Optional[int]]:
        if foreground_hwnd is not None or focus_hwnd is not None:
            return (foreground_hwnd, focus_hwnd)
        if self._get_focus_state is not None:
            return self._get_focus_state()
        return (None, None)

    def _purge_expired_locked(self, now: float) -> None:
        expired = [k for k, entry in self._entries.items() if now >= entry.expires_at]
        for k in expired:
            del self._entries[k]

    def set(
        self,
        hwnd: int,
        child_id: int,
        pid: int,
        session: Any,
        value: Any,
        *,
        foreground_hwnd: Optional[int] = None,
        focus_hwnd: Optional[int] = None,
        ttl: Optional[float] = None,
    ) -> None:
        key = self.make_key(hwnd, child_id, pid, session)
        now = self._clock()
        effective_ttl = self.ttl if ttl is None else float(ttl)
        fg, focus = self._current_focus_state(foreground_hwnd, focus_hwnd)
        with self._lock:
            self._purge_expired_locked(now)
            if key not in self._entries and len(self._entries) >= self.max_entries:
                oldest_key = min(self._entries.items(), key=lambda item: item[1].created_at)[0]
                del self._entries[oldest_key]
            self._entries[key] = _CacheEntry(
                value=value,
                created_at=now,
                expires_at=now + effective_ttl,
                foreground_hwnd=fg,
                focus_hwnd=focus,
            )

    def get(
        self,
        hwnd: int,
        child_id: int = 0,
        pid: int = 0,
        session: Any = None,
        *,
        foreground_hwnd: Optional[int] = None,
        focus_hwnd: Optional[int] = None,
        hwnd_valid: Optional[bool] = None,
    ) -> Optional[Any]:
        key = self.make_key(hwnd, child_id, pid, session)
        now = self._clock()

        is_valid = hwnd_valid
        if is_valid is None and self._is_hwnd_valid is not None:
            is_valid = bool(self._is_hwnd_valid(int(hwnd)))

        fg, focus = self._current_focus_state(foreground_hwnd, focus_hwnd)

        with self._lock:
            entry = self._entries.get(key)
            if entry is None:
                return None

            if now >= entry.expires_at:
                del self._entries[key]
                return None

            if is_valid is False:
                self.invalidate_hwnd(int(hwnd))
                return None

            if (fg is not None or entry.foreground_hwnd is not None) and fg != entry.foreground_hwnd:
                del self._entries[key]
                return None

            if (focus is not None or entry.focus_hwnd is not None) and focus != entry.focus_hwnd:
                del self._entries[key]
                return None

            return entry.value

    def invalidate(self, hwnd: int, child_id: int = 0, pid: int = 0, session: Any = None) -> bool:
        key = self.make_key(hwnd, child_id, pid, session)
        with self._lock:
            return self._entries.pop(key, None) is not None

    def invalidate_hwnd(self, hwnd: int) -> int:
        target = int(hwnd)
        with self._lock:
            keys = [k for k in self._entries if k[0] == target]
            for k in keys:
                del self._entries[k]
            return len(keys)

    def invalidate_all(self) -> int:
        with self._lock:
            count = len(self._entries)
            self._entries.clear()
            return count

    def __len__(self) -> int:
        with self._lock:
            self._purge_expired_locked(self._clock())
            return len(self._entries)


@dataclass(frozen=True)
class FocusToken:
    """Identifies the current foreground/focus/session context."""

    foreground_hwnd: Optional[int] = None
    focus_hwnd: Optional[int] = None
    session: Optional[str] = None


class QueryStatus:
    OK = "ok"
    TIMEOUT = "timeout"
    BUDGET_EXCEEDED = "budget_exceeded"
    QUEUE_FULL = "queue_full"
    RESOURCE_LIMIT = "resource_limit"
    STALE = "stale"
    ERROR = "error"


@dataclass(frozen=True)
class QueryResult:
    """Result envelope returned by SafeQueryExecutor."""

    status: str
    value: Any = None
    error: Optional[BaseException] = None
    elapsed: float = 0.0

    @property
    def ok(self) -> bool:
        return self.status == QueryStatus.OK

    @property
    def timed_out(self) -> bool:
        return self.status in (QueryStatus.TIMEOUT, QueryStatus.BUDGET_EXCEEDED)


class QueryBudget:
    """Tracks remaining wall-clock time across a multi-query survey pass."""

    def __init__(
        self,
        total_budget: float = 0.5,
        clock: Callable[[], float] = time.monotonic,
    ) -> None:
        if total_budget <= 0:
            raise ValueError("total_budget must be > 0")
        self.total_budget = float(total_budget)
        self._clock = clock
        self._started_at = clock()

    def elapsed(self) -> float:
        return max(0.0, self._clock() - self._started_at)

    def remaining(self) -> float:
        return max(0.0, self.total_budget - self.elapsed())

    def exhausted(self) -> bool:
        return self.remaining() <= 0.0


@dataclass
class _QueryTask:
    fn: Callable[..., Any]
    args: Tuple[Any, ...]
    kwargs: Dict[str, Any]
    focus_token: Optional[FocusToken]
    done_event: threading.Event = field(default_factory=threading.Event)
    cancelled: bool = False
    started: bool = False
    result: Optional[QueryResult] = None


class _WorkerHandle:
    """Represents a single isolated daemon worker thread."""

    def __init__(
        self,
        executor: "SafeQueryExecutor",
        worker_init: Optional[Callable[[], None]] = None,
        worker_cleanup: Optional[Callable[[], None]] = None,
    ) -> None:
        self.executor = executor
        self.worker_init = worker_init
        self.worker_cleanup = worker_cleanup
        self.retired = False
        self.current_task: Optional[_QueryTask] = None
        self.initialized = False
        self.thread = threading.Thread(
            target=self._run,
            name="WinlatorSafeQueryWorker",
            daemon=True,
        )

    def start(self) -> None:
        self.thread.start()

    def _run(self) -> None:
        if self.worker_init is not None:
            try:
                self.worker_init()
            except Exception:
                pass
        self.initialized = True
        try:
            while not self.retired:
                task = self.executor._pop_next_task(self)
                if task is None:
                    if self.retired or self.executor._closed:
                        break
                    continue

                if task.cancelled or self.executor._is_token_stale(task.focus_token):
                    task.result = QueryResult(status=QueryStatus.STALE, value=None)
                    task.done_event.set()
                    self.executor._clear_current_task(self, task)
                    continue

                started_at = self.executor._clock()
                try:
                    value = task.fn(*task.args, **task.kwargs)
                    elapsed = max(0.0, self.executor._clock() - started_at)
                    if task.cancelled or self.retired or self.executor._is_token_stale(task.focus_token):
                        task.result = QueryResult(
                            status=QueryStatus.STALE,
                            value=None,
                            elapsed=elapsed,
                        )
                    else:
                        task.result = QueryResult(
                            status=QueryStatus.OK,
                            value=value,
                            elapsed=elapsed,
                        )
                except Exception as exc:
                    elapsed = max(0.0, self.executor._clock() - started_at)
                    if task.cancelled or self.retired or self.executor._is_token_stale(task.focus_token):
                        task.result = QueryResult(
                            status=QueryStatus.STALE,
                            value=None,
                            elapsed=elapsed,
                        )
                    else:
                        task.result = QueryResult(
                            status=QueryStatus.ERROR,
                            value=None,
                            error=exc,
                            elapsed=elapsed,
                        )
                finally:
                    task.done_event.set()
                    self.executor._clear_current_task(self, task)
        finally:
            if self.worker_cleanup is not None:
                try:
                    self.worker_cleanup()
                except Exception:
                    pass
            self.executor._on_worker_exit(self)


class SafeQueryExecutor:
    """Executes potentially blocking accessibility queries on an isolated worker thread.

    Features:
    - Per-query timeout (default 0.15s) and survey-level total budget (default 0.5s).
    - Bounded pending queue (default max 2 waiting tasks).
    - Automatic cancellation/discarding of stale tasks when FocusToken changes.
    - Quarantines hung workers within a strict per-executor limit (default 3).
    - Rejects immediately when all slots are quarantined; recovers on worker exit.
    """

    def __init__(
        self,
        per_query_timeout: float = 0.15,
        total_budget: float = 0.5,
        max_pending: int = 2,
        clock: Callable[[], float] = time.monotonic,
        focus_token_provider: Optional[Callable[[], FocusToken]] = None,
        worker_init: Optional[Callable[[], None]] = None,
        worker_cleanup: Optional[Callable[[], None]] = None,
        max_workers: int = 3,
    ) -> None:
        if not 1 <= max_workers <= 8:
            raise ValueError('max_workers must be between 1 and 8')
        if per_query_timeout <= 0:
            raise ValueError("per_query_timeout must be > 0")
        if total_budget <= 0:
            raise ValueError("total_budget must be > 0")
        if max_pending <= 0:
            raise ValueError("max_pending must be > 0")

        self.per_query_timeout = float(per_query_timeout)
        self.total_budget = float(total_budget)
        self.max_pending = int(max_pending)
        self.max_workers = int(max_workers)
        self._resource_rejections = 0
        self._peak_workers = 0
        self._clock = clock
        self._focus_token_provider = focus_token_provider
        self._worker_init = worker_init
        self._worker_cleanup = worker_cleanup

        self._cond = threading.Condition()
        self._pending: Deque[_QueryTask] = deque()
        self._active_worker: Optional[_WorkerHandle] = None
        self._retired_workers: List[_WorkerHandle] = []
        self._current_focus_token: Optional[FocusToken] = None
        self._closed = False

    def __enter__(self) -> "SafeQueryExecutor":
        return self

    def __exit__(self, exc_type: Any, exc: Any, tb: Any) -> None:
        self.shutdown(wait=False)

    def _effective_focus_token(self) -> Optional[FocusToken]:
        if self._focus_token_provider is not None:
            return self._focus_token_provider()
        return self._current_focus_token

    def _is_token_stale(self, token: Optional[FocusToken]) -> bool:
        if token is None:
            return False
        current = self._effective_focus_token()
        if current is None:
            return False
        return token != current

    def update_focus_token(self, token: Optional[FocusToken]) -> int:
        """Update the active focus token and cancel any queued tasks with older tokens."""
        cancelled_count = 0
        with self._cond:
            self._current_focus_token = token
            if token is not None and self._pending:
                kept: Deque[_QueryTask] = deque()
                while self._pending:
                    task = self._pending.popleft()
                    if task.focus_token is not None and task.focus_token != token:
                        task.cancelled = True
                        task.result = QueryResult(status=QueryStatus.STALE, value=None)
                        task.done_event.set()
                        cancelled_count += 1
                    else:
                        kept.append(task)
                self._pending = kept
        return cancelled_count

    def _ensure_worker_locked(self) -> Optional[_WorkerHandle]:
        if self._active_worker is None or self._active_worker.retired or not self._active_worker.thread.is_alive():
            # Python cannot safely terminate a thread inside a blocked COM call.
            # Count quarantined workers until their cleanup actually finishes.
            if len(self._retired_workers) >= self.max_workers:
                return None
            worker = _WorkerHandle(
                self,
                worker_init=self._worker_init,
                worker_cleanup=self._worker_cleanup,
            )
            self._active_worker = worker
            self._peak_workers = max(self._peak_workers, len(self._retired_workers) + 1)
            worker.start()
        return self._active_worker

    def _pop_next_task(self, worker: _WorkerHandle) -> Optional[_QueryTask]:
        with self._cond:
            while not worker.retired and not self._closed and not self._pending:
                self._cond.wait(timeout=0.05)
            if worker.retired or self._closed or not self._pending:
                return None
            task = self._pending.popleft()
            task.started = True
            worker.current_task = task
            return task

    def _clear_current_task(self, worker: _WorkerHandle, task: _QueryTask) -> None:
        with self._cond:
            if worker.current_task is task:
                worker.current_task = None

    def _on_worker_exit(self, worker: _WorkerHandle) -> None:
        with self._cond:
            if self._active_worker is worker:
                self._active_worker = None
            if worker in self._retired_workers:
                self._retired_workers.remove(worker)
            self._cond.notify_all()

    def _purge_stale_pending_locked(self) -> None:
        if not self._pending:
            return
        kept: Deque[_QueryTask] = deque()
        while self._pending:
            task = self._pending.popleft()
            if task.cancelled or self._is_token_stale(task.focus_token):
                task.cancelled = True
                task.result = QueryResult(status=QueryStatus.STALE, value=None)
                task.done_event.set()
            else:
                kept.append(task)
        self._pending = kept

    def execute(
        self,
        fn: Callable[..., Any],
        *args: Any,
        timeout: Optional[float] = None,
        budget: Optional[QueryBudget] = None,
        focus_token: Optional[FocusToken] = None,
        **kwargs: Any,
    ) -> QueryResult:
        """Run a callable on the isolated worker thread with timeout, budget, and focus checks."""
        started_at = self._clock()
        query_timeout = self.per_query_timeout if timeout is None else float(timeout)
        if query_timeout <= 0:
            raise ValueError("timeout must be > 0")

        if self._is_token_stale(focus_token):
            return QueryResult(status=QueryStatus.STALE, value=None, elapsed=0.0)

        if budget is not None:
            remaining = budget.remaining()
            if remaining <= 0.0:
                return QueryResult(status=QueryStatus.BUDGET_EXCEEDED, value=None, elapsed=0.0)
            effective_timeout = min(query_timeout, remaining)
        else:
            effective_timeout = query_timeout

        task = _QueryTask(
            fn=fn,
            args=args,
            kwargs=kwargs,
            focus_token=focus_token,
        )

        with self._cond:
            if self._closed:
                return QueryResult(
                    status=QueryStatus.ERROR,
                    value=None,
                    error=RuntimeError("SafeQueryExecutor is closed"),
                )
            self._purge_stale_pending_locked()
            if len(self._pending) >= self.max_pending:
                return QueryResult(
                    status=QueryStatus.QUEUE_FULL,
                    value=None,
                    elapsed=max(0.0, self._clock() - started_at),
                )
            if self._ensure_worker_locked() is None:
                self._resource_rejections += 1
                return QueryResult(status=QueryStatus.RESOURCE_LIMIT, value=None,
                                   elapsed=max(0.0, self._clock() - started_at))
            self._pending.append(task)
            self._cond.notify()

        finished = task.done_event.wait(timeout=effective_timeout)
        elapsed = max(0.0, self._clock() - started_at)

        if not finished:
            with self._cond:
                task.cancelled = True
                if task in self._pending:
                    self._pending.remove(task)
                if (
                    self._active_worker is not None
                    and (self._active_worker.current_task is task or not self._active_worker.initialized)
                ):
                    hung_worker = self._active_worker
                    hung_worker.retired = True
                    self._retired_workers.append(hung_worker)
                    self._active_worker = None
                    self._cond.notify_all()
            status = (
                QueryStatus.BUDGET_EXCEEDED
                if (budget is not None and budget.exhausted())
                else QueryStatus.TIMEOUT
            )
            return QueryResult(status=status, value=None, elapsed=elapsed)

        if self._is_token_stale(focus_token):
            return QueryResult(status=QueryStatus.STALE, value=None, elapsed=elapsed)

        if task.result is None:
            return QueryResult(status=QueryStatus.TIMEOUT, value=None, elapsed=elapsed)

        return task.result

    def execute_or_none(
        self,
        fn: Callable[..., Any],
        *args: Any,
        timeout: Optional[float] = None,
        budget: Optional[QueryBudget] = None,
        focus_token: Optional[FocusToken] = None,
        **kwargs: Any,
    ) -> Optional[Any]:
        """Convenience wrapper returning the value on success or None on timeout/stale/error."""
        res = self.execute(
            fn,
            *args,
            timeout=timeout,
            budget=budget,
            focus_token=focus_token,
            **kwargs,
        )
        return res.value if res.ok else None

    def survey(
        self,
        items: Sequence[Any],
        query_fn: Callable[[Any], Any],
        *,
        total_budget: Optional[float] = None,
        per_query_timeout: Optional[float] = None,
        focus_token: Optional[FocusToken] = None,
    ) -> List[QueryResult]:
        """Execute a sequence of queries bounded by a shared total_budget."""
        budget = QueryBudget(
            total_budget=self.total_budget if total_budget is None else total_budget,
            clock=self._clock,
        )
        results: List[QueryResult] = []
        for item in items:
            if self._is_token_stale(focus_token):
                results.append(QueryResult(status=QueryStatus.STALE, value=None))
                continue
            if budget.exhausted():
                results.append(QueryResult(status=QueryStatus.BUDGET_EXCEEDED, value=None))
                continue
            res = self.execute(
                query_fn,
                item,
                timeout=per_query_timeout,
                budget=budget,
                focus_token=focus_token,
            )
            results.append(res)
        return results

    def stats(self) -> Dict[str, int]:
        with self._cond:
            return {
                "pending": len(self._pending),
                "has_active_worker": 1 if (self._active_worker is not None and not self._active_worker.retired) else 0,
                "retired_workers": len(self._retired_workers),
                "max_workers": self.max_workers,
                "peak_workers": self._peak_workers,
                "resource_rejections": self._resource_rejections,
            }

    def shutdown(self, wait: bool = False, timeout: float = 0.2) -> None:
        with self._cond:
            self._closed = True
            while self._pending:
                task = self._pending.popleft()
                task.cancelled = True
                task.result = QueryResult(status=QueryStatus.STALE, value=None)
                task.done_event.set()
            worker = self._active_worker
            if worker is not None:
                worker.retired = True
                task = worker.current_task
                if task is not None:
                    task.cancelled = True
                    task.result = QueryResult(status=QueryStatus.STALE, value=None)
                    task.done_event.set()
            workers = list(self._retired_workers)
            if worker is not None:
                workers.append(worker)
            self._cond.notify_all()
        if wait:
            deadline = time.monotonic() + max(0.0, timeout)
            for entry in workers:
                if entry.thread is not threading.current_thread() and entry.thread.is_alive():
                    entry.thread.join(timeout=max(0.0, deadline-time.monotonic()))
