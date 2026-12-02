#!/usr/bin/env python3
"""Cross-process 32/64-bit Win32 control reader and remote memory guard.

Provides:
- detect_process_arch(pid): Detects target process architecture ('x86' or 'x64')
  via IsWow64Process2 (when exported by kernel32) with safe fallback to
  IsWow64Process + GetNativeSystemInfo for Wine compatibility.
- Exact Windows x86 and x64 ABI ctypes structures:
  LVITEMW_32/64, TVITEMW_32/64, TCITEMW_32/64, TBBUTTON_32/64, HDITEMW_32/64.
- RemoteMemoryGuard: Manages VirtualAllocEx/WriteProcessMemory/ReadProcessMemory/
  VirtualFreeEx with minimal process rights, 64 KB allocation cap, and
  leak-on-timeout protection to prevent target process crashes.
- CrossProcessReader: Routes same-arch reads through SendMessageTimeoutW +
  RemoteMemoryGuard, and cross-arch reads through winlator-xproc-x86.exe or
  winlator-xproc-x64.exe without a console window.
"""
from __future__ import annotations

from collections import deque
import ctypes
from ctypes import wintypes
from dataclasses import dataclass
import json
import os
from pathlib import Path
import subprocess
import sys
import threading
import time
from typing import Any, Callable, ClassVar


# Process access rights (minimal set required for query + VM read/write/op)
PROCESS_QUERY_INFORMATION = 0x0400
PROCESS_QUERY_LIMITED_INFORMATION = 0x1000
PROCESS_VM_OPERATION = 0x0008
PROCESS_VM_READ = 0x0010
PROCESS_VM_WRITE = 0x0020
MINIMAL_PROCESS_ACCESS = (
    PROCESS_QUERY_INFORMATION
    | PROCESS_VM_OPERATION
    | PROCESS_VM_READ
    | PROCESS_VM_WRITE
)

# VirtualAllocEx / VirtualFreeEx constants
MEM_COMMIT = 0x1000
MEM_RESERVE = 0x2000
MEM_RELEASE = 0x8000
PAGE_READWRITE = 0x04

# Maximum remote allocation size (64 KB)
MAX_REMOTE_ALLOC_SIZE = 65536

# Maximum number of leaked allocation records retained on timeout
MAX_LEAKED_ALLOCATIONS = 256

# Machine architecture constants (winnt.h)
IMAGE_FILE_MACHINE_UNKNOWN = 0x0000
IMAGE_FILE_MACHINE_I386 = 0x014C
IMAGE_FILE_MACHINE_ARMNT = 0x01C4
IMAGE_FILE_MACHINE_AMD64 = 0x8664
IMAGE_FILE_MACHINE_ARM64 = 0xAA64

PROCESSOR_ARCHITECTURE_INTEL = 0
PROCESSOR_ARCHITECTURE_AMD64 = 9
PROCESSOR_ARCHITECTURE_ARM64 = 12

# SendMessageTimeoutW constants
SMTO_NORMAL = 0x0000
SMTO_ABORTIFHUNG = 0x0002
ERROR_TIMEOUT = 1460

# Subprocess creation flags
CREATE_NO_WINDOW = 0x08000000

# Common Control messages & masks
LVM_GETITEMTEXTW = 0x1073
LVIF_TEXT = 0x0001

TVM_GETITEMW = 0x113E
TVIF_TEXT = 0x0001
TVIF_STATE = 0x0008
TVIF_HANDLE = 0x0010
TVIF_CHILDREN = 0x0040

TCM_GETITEMW = 0x133C
TCIF_TEXT = 0x0001

TB_GETBUTTON = 0x0417
TB_GETBUTTONTEXTW = 0x044B

HDM_GETITEMW = 0x120B
HDI_TEXT = 0x0002


# ---------------------------------------------------------------------------
# Win32 Structures (32-bit x86 and 64-bit x64 ABI)
# ---------------------------------------------------------------------------

class SYSTEM_INFO(ctypes.Structure):
    _fields_ = [
        ("wProcessorArchitecture", ctypes.c_uint16),
        ("wReserved", ctypes.c_uint16),
        ("dwPageSize", ctypes.c_uint32),
        ("lpMinimumApplicationAddress", ctypes.c_size_t),
        ("lpMaximumApplicationAddress", ctypes.c_size_t),
        ("dwActiveProcessorMask", ctypes.c_size_t),
        ("dwNumberOfProcessors", ctypes.c_uint32),
        ("dwProcessorType", ctypes.c_uint32),
        ("dwAllocationGranularity", ctypes.c_uint32),
        ("wProcessorLevel", ctypes.c_uint16),
        ("wProcessorRevision", ctypes.c_uint16),
    ]


class LVITEMW_32(ctypes.Structure):
    _fields_ = [
        ("mask", ctypes.c_uint32),
        ("iItem", ctypes.c_int32),
        ("iSubItem", ctypes.c_int32),
        ("state", ctypes.c_uint32),
        ("stateMask", ctypes.c_uint32),
        ("pszText", ctypes.c_uint32),
        ("cchTextMax", ctypes.c_int32),
        ("iImage", ctypes.c_int32),
        ("lParam", ctypes.c_uint32),
        ("iIndent", ctypes.c_int32),
        ("iGroupId", ctypes.c_int32),
        ("cColumns", ctypes.c_uint32),
        ("puColumns", ctypes.c_uint32),
        ("piColFmt", ctypes.c_uint32),
        ("iGroup", ctypes.c_int32),
    ]


class LVITEMW_64(ctypes.Structure):
    _fields_ = [
        ("mask", ctypes.c_uint32),
        ("iItem", ctypes.c_int32),
        ("iSubItem", ctypes.c_int32),
        ("state", ctypes.c_uint32),
        ("stateMask", ctypes.c_uint32),
        ("pszText", ctypes.c_uint64),
        ("cchTextMax", ctypes.c_int32),
        ("iImage", ctypes.c_int32),
        ("lParam", ctypes.c_uint64),
        ("iIndent", ctypes.c_int32),
        ("iGroupId", ctypes.c_int32),
        ("cColumns", ctypes.c_uint32),
        ("puColumns", ctypes.c_uint64),
        ("piColFmt", ctypes.c_uint64),
        ("iGroup", ctypes.c_int32),
    ]


class TVITEMW_32(ctypes.Structure):
    _fields_ = [
        ("mask", ctypes.c_uint32),
        ("hItem", ctypes.c_uint32),
        ("state", ctypes.c_uint32),
        ("stateMask", ctypes.c_uint32),
        ("pszText", ctypes.c_uint32),
        ("cchTextMax", ctypes.c_int32),
        ("iImage", ctypes.c_int32),
        ("iSelectedImage", ctypes.c_int32),
        ("cChildren", ctypes.c_int32),
        ("lParam", ctypes.c_uint32),
    ]


class TVITEMW_64(ctypes.Structure):
    _fields_ = [
        ("mask", ctypes.c_uint32),
        ("hItem", ctypes.c_uint64),
        ("state", ctypes.c_uint32),
        ("stateMask", ctypes.c_uint32),
        ("pszText", ctypes.c_uint64),
        ("cchTextMax", ctypes.c_int32),
        ("iImage", ctypes.c_int32),
        ("iSelectedImage", ctypes.c_int32),
        ("cChildren", ctypes.c_int32),
        ("lParam", ctypes.c_uint64),
    ]


class TCITEMW_32(ctypes.Structure):
    _fields_ = [
        ("mask", ctypes.c_uint32),
        ("dwState", ctypes.c_uint32),
        ("dwStateMask", ctypes.c_uint32),
        ("pszText", ctypes.c_uint32),
        ("cchTextMax", ctypes.c_int32),
        ("iImage", ctypes.c_int32),
        ("lParam", ctypes.c_uint32),
    ]


class TCITEMW_64(ctypes.Structure):
    _fields_ = [
        ("mask", ctypes.c_uint32),
        ("dwState", ctypes.c_uint32),
        ("dwStateMask", ctypes.c_uint32),
        ("pszText", ctypes.c_uint64),
        ("cchTextMax", ctypes.c_int32),
        ("iImage", ctypes.c_int32),
        ("lParam", ctypes.c_uint64),
    ]


class TBBUTTON_32(ctypes.Structure):
    _fields_ = [
        ("iBitmap", ctypes.c_int32),
        ("idCommand", ctypes.c_int32),
        ("fsState", ctypes.c_uint8),
        ("fsStyle", ctypes.c_uint8),
        ("bReserved", ctypes.c_uint8 * 2),
        ("dwData", ctypes.c_uint32),
        ("iString", ctypes.c_int32),
    ]


class TBBUTTON_64(ctypes.Structure):
    _fields_ = [
        ("iBitmap", ctypes.c_int32),
        ("idCommand", ctypes.c_int32),
        ("fsState", ctypes.c_uint8),
        ("fsStyle", ctypes.c_uint8),
        ("bReserved", ctypes.c_uint8 * 6),
        ("dwData", ctypes.c_uint64),
        ("iString", ctypes.c_int64),
    ]


class HDITEMW_32(ctypes.Structure):
    _fields_ = [
        ("mask", ctypes.c_uint32),
        ("cxy", ctypes.c_int32),
        ("pszText", ctypes.c_uint32),
        ("hbm", ctypes.c_uint32),
        ("cchTextMax", ctypes.c_int32),
        ("fmt", ctypes.c_int32),
        ("lParam", ctypes.c_uint32),
        ("iImage", ctypes.c_int32),
        ("iOrder", ctypes.c_int32),
        ("type", ctypes.c_uint32),
        ("pvFilter", ctypes.c_uint32),
        ("state", ctypes.c_uint32),
    ]


class HDITEMW_64(ctypes.Structure):
    _fields_ = [
        ("mask", ctypes.c_uint32),
        ("cxy", ctypes.c_int32),
        ("pszText", ctypes.c_uint64),
        ("hbm", ctypes.c_uint64),
        ("cchTextMax", ctypes.c_int32),
        ("fmt", ctypes.c_int32),
        ("lParam", ctypes.c_uint64),
        ("iImage", ctypes.c_int32),
        ("iOrder", ctypes.c_int32),
        ("type", ctypes.c_uint32),
        ("pvFilter", ctypes.c_uint64),
        ("state", ctypes.c_uint32),
    ]


# ---------------------------------------------------------------------------
# Win32 API Binding Layer (lazy & mock-friendly for Linux/Wine/Windows)
# ---------------------------------------------------------------------------

class Win32API:
    """Thin wrapper around kernel32 and user32 for Windows/Wine & unit testing."""

    def __init__(self, kernel32: Any = None, user32: Any = None) -> None:
        self._kernel32 = kernel32
        self._user32 = user32

    @property
    def kernel32(self) -> Any:
        if self._kernel32 is None:
            windll = getattr(ctypes, "windll", None)
            if windll is None:
                raise RuntimeError("Win32 kernel32 is only available on Windows/Wine")
            self._kernel32 = windll.kernel32
        return self._kernel32

    @property
    def user32(self) -> Any:
        if self._user32 is None:
            windll = getattr(ctypes, "windll", None)
            if windll is None:
                raise RuntimeError("Win32 user32 is only available on Windows/Wine")
            self._user32 = windll.user32
        return self._user32

    def get_last_error(self) -> int:
        if hasattr(self.kernel32, "GetLastError"):
            return int(self.kernel32.GetLastError())
        return int(ctypes.get_last_error())


_DEFAULT_API = Win32API()


def detect_current_arch() -> str:
    """Return the architecture of the current Python process ('x86' or 'x64')."""
    return "x64" if ctypes.sizeof(ctypes.c_void_p) == 8 else "x86"


def _arch_from_machine(machine: int) -> str:
    if machine in (IMAGE_FILE_MACHINE_AMD64, IMAGE_FILE_MACHINE_ARM64):
        return "x64"
    return "x86"


def detect_process_arch(pid: int, api: Win32API | None = None) -> str:
    """Detect whether target process `pid` is 32-bit ('x86') or 64-bit ('x64').

    Uses IsWow64Process2 (resolved via GetProcAddress on kernel32) when
    available, and falls back safely to IsWow64Process + GetNativeSystemInfo
    for Wine / older Windows compatibility.
    """
    if pid <= 0:
        raise ValueError(f"Invalid process ID: {pid}")

    win32 = api or _DEFAULT_API
    k32 = win32.kernel32

    h_process = k32.OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, False, pid)
    if not h_process:
        h_process = k32.OpenProcess(PROCESS_QUERY_INFORMATION, False, pid)
    if not h_process:
        raise OSError(f"OpenProcess failed for pid={pid} (error={win32.get_last_error()})")

    try:
        # 1. Try IsWow64Process2 via GetProcAddress
        proc_addr = 0
        if hasattr(k32, "GetModuleHandleW") and hasattr(k32, "GetProcAddress"):
            h_k32 = k32.GetModuleHandleW("kernel32.dll")
            if h_k32:
                proc_addr = k32.GetProcAddress(h_k32, b"IsWow64Process2")

        if proc_addr:
            is_wow64_2 = _resolve_is_wow64_process2(k32, proc_addr)
            process_machine = ctypes.c_uint16(0)
            native_machine = ctypes.c_uint16(0)
            if is_wow64_2(
                h_process,
                ctypes.byref(process_machine),
                ctypes.byref(native_machine),
            ):
                if process_machine.value != IMAGE_FILE_MACHINE_UNKNOWN:
                    return _arch_from_machine(process_machine.value)
                return _arch_from_machine(native_machine.value)

        # 2. Fallback: GetNativeSystemInfo + IsWow64Process (Wine-compatible)
        sys_info = SYSTEM_INFO()
        k32.GetNativeSystemInfo(ctypes.byref(sys_info))
        if sys_info.wProcessorArchitecture not in (
            PROCESSOR_ARCHITECTURE_AMD64,
            PROCESSOR_ARCHITECTURE_ARM64,
        ):
            return "x86"

        is_wow64 = wintypes.BOOL(0)
        if not k32.IsWow64Process(h_process, ctypes.byref(is_wow64)):
            raise OSError(
                f"IsWow64Process failed for pid={pid} (error={win32.get_last_error()})"
            )
        return "x86" if is_wow64.value else "x64"
    finally:
        k32.CloseHandle(h_process)


def _resolve_is_wow64_process2(k32: Any, proc_addr: Any) -> Callable[..., Any]:
    """Turn a GetProcAddress result into a callable IsWow64Process2."""
    if callable(proc_addr):
        return proc_addr
    win_func_type = getattr(ctypes, "WINFUNCTYPE", None)
    if win_func_type is not None:
        proto = win_func_type(
            wintypes.BOOL,
            wintypes.HANDLE,
            ctypes.POINTER(ctypes.c_uint16),
            ctypes.POINTER(ctypes.c_uint16),
        )
        return proto(proc_addr)
    # Non-Windows mock fallback
    return getattr(k32, "IsWow64Process2")


# ---------------------------------------------------------------------------
# RemoteMemoryGuard
# ---------------------------------------------------------------------------

@dataclass(frozen=True)
class LeakedAllocation:
    pid: int
    address: int
    size: int


class RemoteMemoryGuard:
    """Context manager for safe remote process memory allocation.

    - Opens process with minimal access rights (0x0400 | 0x0008 | 0x0010 | 0x0020).
    - Enforces a maximum allocation size (default 64 KB).
    - If mark_timed_out() is called, skips VirtualFreeEx in __exit__ and
      records the allocation in `leaked_on_timeout` to avoid crashing the target
      process while it may still be using the buffer.
    """

    leaked_on_timeout: ClassVar[deque[LeakedAllocation]] = deque(
        maxlen=MAX_LEAKED_ALLOCATIONS
    )
    _stats_lock: ClassVar[threading.Lock] = threading.Lock()
    _pid_stats: ClassVar[dict[int, dict[str, int]]] = {}
    tripped_pids: ClassVar[set[int]] = set()

    @classmethod
    def _record_timeout_leak(cls, pid: int, address: int, size: int) -> None:
        with cls._stats_lock:
            cls.leaked_on_timeout.append(
                LeakedAllocation(pid=pid, address=address, size=size)
            )
            entry = cls._pid_stats.setdefault(
                pid, {"timeout_count": 0, "leaked_count": 0, "leaked_bytes": 0}
            )
            entry["timeout_count"] += 1
            entry["leaked_count"] += 1
            entry["leaked_bytes"] += size

    @classmethod
    def mark_pid_tripped(cls, pid: int) -> None:
        with cls._stats_lock:
            cls.tripped_pids.add(pid)

    @classmethod
    def clear_pid_tripped(cls, pid: int | None = None) -> None:
        with cls._stats_lock:
            if pid is None:
                cls.tripped_pids.clear()
            else:
                cls.tripped_pids.discard(pid)

    @classmethod
    def stats(cls, pid: int | None = None) -> dict[str, Any]:
        with cls._stats_lock:
            if pid is not None:
                entry = cls._pid_stats.get(
                    pid, {"timeout_count": 0, "leaked_count": 0, "leaked_bytes": 0}
                )
                return {
                    "pid": pid,
                    "timeout_count": entry["timeout_count"],
                    "leaked_count": entry["leaked_count"],
                    "leaked_bytes": entry["leaked_bytes"],
                    "tripped": pid in cls.tripped_pids,
                }
            return {
                "timeout_count": sum(s["timeout_count"] for s in cls._pid_stats.values()),
                "leaked_count": sum(s["leaked_count"] for s in cls._pid_stats.values()),
                "leaked_bytes": sum(s["leaked_bytes"] for s in cls._pid_stats.values()),
                "retained_leaks": len(cls.leaked_on_timeout),
                "tripped_pids": sorted(cls.tripped_pids),
                "by_pid": {p: dict(s) for p, s in cls._pid_stats.items()},
            }

    @classmethod
    def clear_stats(cls) -> None:
        with cls._stats_lock:
            cls.leaked_on_timeout.clear()
            cls._pid_stats.clear()
            cls.tripped_pids.clear()

    def __init__(
        self,
        pid: int,
        size: int,
        *,
        max_size: int = MAX_REMOTE_ALLOC_SIZE,
        api: Win32API | None = None,
    ) -> None:
        if pid <= 0:
            raise ValueError(f"Invalid process ID: {pid}")
        if size <= 0 or size > max_size:
            raise ValueError(
                f"Allocation size {size} out of allowed bounds (1..{max_size} bytes)"
            )
        self.pid = pid
        self.size = size
        self.max_size = max_size
        self._api = api or _DEFAULT_API
        self.h_process: Any = None
        self.address: int = 0
        self.timed_out: bool = False
        self.freed: bool = False

    def __enter__(self) -> RemoteMemoryGuard:
        k32 = self._api.kernel32
        h_proc = k32.OpenProcess(MINIMAL_PROCESS_ACCESS, False, self.pid)
        if not h_proc:
            raise OSError(
                f"OpenProcess failed for pid={self.pid} (error={self._api.get_last_error()})"
            )
        self.h_process = h_proc
        addr = k32.VirtualAllocEx(
            h_proc,
            None,
            self.size,
            MEM_COMMIT | MEM_RESERVE,
            PAGE_READWRITE,
        )
        if not addr:
            err = self._api.get_last_error()
            k32.CloseHandle(h_proc)
            self.h_process = None
            raise OSError(f"VirtualAllocEx failed for pid={self.pid} (error={err})")
        self.address = int(addr)
        return self

    def __exit__(self, exc_type: Any, exc_val: Any, exc_tb: Any) -> None:
        k32 = self._api.kernel32
        try:
            if self.address and self.h_process:
                if self.timed_out:
                    self.__class__._record_timeout_leak(
                        self.pid,
                        self.address,
                        self.size,
                    )
                else:
                    k32.VirtualFreeEx(self.h_process, self.address, 0, MEM_RELEASE)
                    self.freed = True
        finally:
            if self.h_process:
                k32.CloseHandle(self.h_process)
                self.h_process = None

    def mark_timed_out(self) -> None:
        """Mark the remote operation as timed out so memory is not freed."""
        self.timed_out = True

    def write(self, data: bytes, offset: int = 0) -> None:
        if not self.h_process or not self.address:
            raise RuntimeError("RemoteMemoryGuard is not active")
        if offset < 0 or offset + len(data) > self.size:
            raise ValueError("Write exceeds allocated remote buffer")
        written = ctypes.c_size_t(0)
        buf = ctypes.create_string_buffer(data, len(data))
        ok = self._api.kernel32.WriteProcessMemory(
            self.h_process,
            self.address + offset,
            buf,
            len(data),
            ctypes.byref(written),
        )
        if not ok:
            raise OSError(
                f"WriteProcessMemory failed (error={self._api.get_last_error()})"
            )

    def read(self, size: int | None = None, offset: int = 0) -> bytes:
        if not self.h_process or not self.address:
            raise RuntimeError("RemoteMemoryGuard is not active")
        read_size = self.size - offset if size is None else size
        if offset < 0 or read_size < 0 or offset + read_size > self.size:
            raise ValueError("Read exceeds allocated remote buffer")
        if read_size == 0:
            return b""
        buf = ctypes.create_string_buffer(read_size)
        bytes_read = ctypes.c_size_t(0)
        ok = self._api.kernel32.ReadProcessMemory(
            self.h_process,
            self.address + offset,
            buf,
            read_size,
            ctypes.byref(bytes_read),
        )
        if not ok:
            raise OSError(
                f"ReadProcessMemory failed (error={self._api.get_last_error()})"
            )
        return buf.raw[: bytes_read.value]


# ---------------------------------------------------------------------------
# CrossProcessReader
# ---------------------------------------------------------------------------

def _decode_utf16_z(raw: bytes) -> str:
    text = raw.decode("utf-16-le", errors="replace")
    nul = text.find("\x00")
    return text if nul == -1 else text[:nul]


@dataclass
class _CircuitState:
    consecutive_timeouts: int = 0
    open_until: float = 0.0
    timeout_count: int = 0
    leaked_count: int = 0
    leaked_bytes: int = 0
    trip_count: int = 0


class CrossProcessReader:
    """Reads Win32 common-control data safely across 32-bit and 64-bit processes."""

    def __init__(
        self,
        *,
        api: Win32API | None = None,
        helper_dir: Path | str | None = None,
        timeout_ms: int = 2000,
        max_consecutive_timeouts: int = 3,
        cooldown_seconds: float = 5.0,
        clock_fn: Callable[[], float] | None = None,
        subprocess_runner: Callable[..., subprocess.CompletedProcess[str]] | None = None,
        current_arch_fn: Callable[[], str] | None = None,
        target_arch_fn: Callable[[int], str] | None = None,
    ) -> None:
        if max_consecutive_timeouts < 1:
            raise ValueError("max_consecutive_timeouts must be >= 1")
        if cooldown_seconds < 0.0:
            raise ValueError("cooldown_seconds must be >= 0.0")
        self._api = api or _DEFAULT_API
        if helper_dir:
            self.helper_dir = Path(helper_dir)
        else:
            shim_dir = Path(r"C:\winlator-nvda\shim")
            self.helper_dir = shim_dir if (os.name == "nt" and shim_dir.is_dir()) else Path(__file__).resolve().parent
        self.timeout_ms = timeout_ms
        self.max_consecutive_timeouts = max_consecutive_timeouts
        self.cooldown_seconds = cooldown_seconds
        self._clock_fn = clock_fn or time.monotonic
        self._circuit_lock = threading.Lock()
        self._circuits: dict[int, _CircuitState] = {}
        self._run_subprocess = subprocess_runner or subprocess.run
        self._current_arch_fn = current_arch_fn or detect_current_arch
        self._target_arch_fn = target_arch_fn or (
            lambda pid: detect_process_arch(pid, api=self._api)
        )

    def _ensure_circuit_closed(self, pid: int) -> None:
        with self._circuit_lock:
            state = self._circuits.get(pid)
            if state is None or state.open_until <= 0.0:
                return
            now = self._clock_fn()
            if now < state.open_until:
                remaining = state.open_until - now
                raise TimeoutError(
                    f"Circuit breaker open for pid={pid} ({remaining:.2f}s remaining)"
                )
            # Cooldown expired: allow a half-open probe
            state.open_until = 0.0
            RemoteMemoryGuard.clear_pid_tripped(pid)

    def _record_timeout(self, pid: int, *, leaked_bytes: int = 0) -> None:
        with self._circuit_lock:
            state = self._circuits.setdefault(pid, _CircuitState())
            state.consecutive_timeouts += 1
            state.timeout_count += 1
            if leaked_bytes > 0:
                state.leaked_count += 1
                state.leaked_bytes += leaked_bytes
            if state.consecutive_timeouts >= self.max_consecutive_timeouts:
                state.open_until = self._clock_fn() + self.cooldown_seconds
                state.trip_count += 1
                RemoteMemoryGuard.mark_pid_tripped(pid)

    def _record_success(self, pid: int) -> None:
        with self._circuit_lock:
            state = self._circuits.get(pid)
            if state is not None:
                state.consecutive_timeouts = 0
                state.open_until = 0.0
                RemoteMemoryGuard.clear_pid_tripped(pid)

    def reset_circuit_breaker(self, pid: int | None = None) -> None:
        """Reset circuit breaker state for a specific pid or all pids."""
        with self._circuit_lock:
            if pid is None:
                for p, state in self._circuits.items():
                    state.consecutive_timeouts = 0
                    state.open_until = 0.0
                    RemoteMemoryGuard.clear_pid_tripped(p)
            else:
                state = self._circuits.get(pid)
                if state is not None:
                    state.consecutive_timeouts = 0
                    state.open_until = 0.0
                RemoteMemoryGuard.clear_pid_tripped(pid)

    def stats(self) -> dict[str, Any]:
        """Return per-pid and aggregate timeout, leak, and circuit breaker stats."""
        now = self._clock_fn()
        with self._circuit_lock:
            tripped_pids: list[int] = []
            by_pid: dict[int, dict[str, Any]] = {}
            total_timeouts = 0
            total_leaked_count = 0
            total_leaked_bytes = 0
            for p, state in self._circuits.items():
                is_open = state.open_until > 0.0 and now < state.open_until
                if is_open:
                    tripped_pids.append(p)
                total_timeouts += state.timeout_count
                total_leaked_count += state.leaked_count
                total_leaked_bytes += state.leaked_bytes
                by_pid[p] = {
                    "timeout_count": state.timeout_count,
                    "leaked_count": state.leaked_count,
                    "leaked_bytes": state.leaked_bytes,
                    "consecutive_timeouts": state.consecutive_timeouts,
                    "circuit_open": is_open,
                    "trip_count": state.trip_count,
                }
            return {
                "timeout_count": total_timeouts,
                "leaked_count": total_leaked_count,
                "leaked_bytes": total_leaked_bytes,
                "tripped_pids": sorted(tripped_pids),
                "by_pid": by_pid,
            }

    def get_window_pid(self, hwnd: int) -> int:
        pid = wintypes.DWORD(0)
        self._api.user32.GetWindowThreadProcessId(hwnd, ctypes.byref(pid))
        if not pid.value:
            raise OSError(
                f"GetWindowThreadProcessId failed for hwnd={hwnd:#x} "
                f"(error={self._api.get_last_error()})"
            )
        return int(pid.value)

    def helper_path_for_arch(self, target_arch: str) -> Path:
        if target_arch == "x86":
            return self.helper_dir / "winlator-xproc-x86.exe"
        if target_arch == "x64":
            return self.helper_dir / "winlator-xproc-x64.exe"
        raise ValueError(f"Unsupported target architecture: {target_arch}")

    def _invoke_helper(self, target_arch: str, payload: dict[str, Any]) -> dict[str, Any]:
        helper = self.helper_path_for_arch(target_arch)
        kwargs: dict[str, Any] = {
            "input": json.dumps(payload),
            "capture_output": True,
            "text": True,
            "timeout": max(0.5, self.timeout_ms / 1000.0),
            "check": False,
        }
        if os.name == "nt":
            kwargs["creationflags"] = CREATE_NO_WINDOW
        else:
            kwargs["creationflags"] = CREATE_NO_WINDOW

        try:
            proc = self._run_subprocess([str(helper)], **kwargs)
        except subprocess.TimeoutExpired as exc:
            raise TimeoutError(
                f"Helper {helper.name} timed out after {kwargs['timeout']}s"
            ) from exc
        if proc.returncode != 0:
            raise RuntimeError(
                f"Helper {helper.name} failed (rc={proc.returncode}): {proc.stderr.strip()}"
            )
        return json.loads(proc.stdout)

    def _send_message_timeout(
        self, hwnd: int, msg: int, wparam: int, lparam: int, guard: RemoteMemoryGuard
    ) -> int:
        result = ctypes.c_size_t(0)
        ok = self._api.user32.SendMessageTimeoutW(
            hwnd,
            msg,
            wparam,
            lparam,
            SMTO_ABORTIFHUNG,
            self.timeout_ms,
            ctypes.byref(result),
        )
        if not ok:
            err = self._api.get_last_error()
            if err in (0, ERROR_TIMEOUT):
                guard.mark_timed_out()
                raise TimeoutError(
                    f"SendMessageTimeoutW timed out for hwnd={hwnd:#x}, msg={msg:#x}"
                )
            raise OSError(
                f"SendMessageTimeoutW failed for hwnd={hwnd:#x}, msg={msg:#x} (error={err})"
            )
        return int(result.value)

    def read_listview_item_text(
        self, hwnd: int, item: int, subitem: int = 0, max_chars: int = 512, pid: int | None = None
    ) -> str:
        target_pid = pid if pid is not None else self.get_window_pid(hwnd)
        self._ensure_circuit_closed(target_pid)
        current_arch = self._current_arch_fn()
        target_arch = self._target_arch_fn(target_pid)

        if current_arch != target_arch:
            try:
                resp = self._invoke_helper(
                    target_arch,
                    {
                        "op": "listview_item_text",
                        "hwnd": hwnd,
                        "pid": target_pid,
                        "item": item,
                        "subitem": subitem,
                        "max_chars": max_chars,
                        "timeout_ms": self.timeout_ms,
                    },
                )
            except TimeoutError:
                self._record_timeout(target_pid, leaked_bytes=0)
                raise
            self._record_success(target_pid)
            return str(resp.get("text", ""))

        struct_cls = LVITEMW_64 if current_arch == "x64" else LVITEMW_32
        struct_size = ctypes.sizeof(struct_cls)
        text_bytes = max_chars * 2
        alloc_size = struct_size + text_bytes
        try:
            with RemoteMemoryGuard(target_pid, alloc_size, api=self._api) as guard:
                lv = struct_cls()
                lv.mask = LVIF_TEXT
                lv.iItem = item
                lv.iSubItem = subitem
                lv.pszText = guard.address + struct_size
                lv.cchTextMax = max_chars
                guard.write(bytes(lv), offset=0)
                self._send_message_timeout(hwnd, LVM_GETITEMTEXTW, item, guard.address, guard)
                raw_text = guard.read(text_bytes, offset=struct_size)
                self._record_success(target_pid)
                return _decode_utf16_z(raw_text)
        except TimeoutError:
            self._record_timeout(target_pid, leaked_bytes=alloc_size)
            raise

    def read_treeview_item_text(
        self, hwnd: int, hitem: int, max_chars: int = 512, pid: int | None = None
    ) -> str:
        target_pid = pid if pid is not None else self.get_window_pid(hwnd)
        self._ensure_circuit_closed(target_pid)
        current_arch = self._current_arch_fn()
        target_arch = self._target_arch_fn(target_pid)

        if current_arch != target_arch:
            try:
                resp = self._invoke_helper(
                    target_arch,
                    {
                        "op": "treeview_item_text",
                        "hwnd": hwnd,
                        "pid": target_pid,
                        "hitem": hitem,
                        "max_chars": max_chars,
                        "timeout_ms": self.timeout_ms,
                    },
                )
            except TimeoutError:
                self._record_timeout(target_pid, leaked_bytes=0)
                raise
            self._record_success(target_pid)
            return str(resp.get("text", ""))

        struct_cls = TVITEMW_64 if current_arch == "x64" else TVITEMW_32
        struct_size = ctypes.sizeof(struct_cls)
        text_bytes = max_chars * 2
        alloc_size = struct_size + text_bytes
        try:
            with RemoteMemoryGuard(target_pid, alloc_size, api=self._api) as guard:
                tv = struct_cls()
                tv.mask = TVIF_TEXT | TVIF_HANDLE
                tv.hItem = hitem
                tv.pszText = guard.address + struct_size
                tv.cchTextMax = max_chars
                guard.write(bytes(tv), offset=0)
                self._send_message_timeout(hwnd, TVM_GETITEMW, 0, guard.address, guard)
                raw_text = guard.read(text_bytes, offset=struct_size)
                self._record_success(target_pid)
                return _decode_utf16_z(raw_text)
        except TimeoutError:
            self._record_timeout(target_pid, leaked_bytes=alloc_size)
            raise

    def read_treeview_item_info(
        self, hwnd: int, hitem: int, max_chars: int = 512, pid: int | None = None
    ) -> dict[str, Any]:
        target_pid = pid if pid is not None else self.get_window_pid(hwnd)
        self._ensure_circuit_closed(target_pid)
        current_arch = self._current_arch_fn()
        target_arch = self._target_arch_fn(target_pid)

        if current_arch != target_arch:
            try:
                resp = self._invoke_helper(
                    target_arch,
                    {
                        "op": "treeview_item_info",
                        "hwnd": hwnd,
                        "pid": target_pid,
                        "hitem": hitem,
                        "max_chars": max_chars,
                        "timeout_ms": self.timeout_ms,
                    },
                )
            except TimeoutError:
                self._record_timeout(target_pid, leaked_bytes=0)
                raise
            self._record_success(target_pid)
            return {
                "text": str(resp.get("text", "")),
                "state": int(resp.get("state", 0)),
                "children": int(resp.get("children", 0)),
            }

        struct_cls = TVITEMW_64 if current_arch == "x64" else TVITEMW_32
        struct_size = ctypes.sizeof(struct_cls)
        text_bytes = max_chars * 2
        alloc_size = struct_size + text_bytes
        try:
            with RemoteMemoryGuard(target_pid, alloc_size, api=self._api) as guard:
                tv = struct_cls()
                tv.mask = TVIF_TEXT | TVIF_STATE | TVIF_CHILDREN | TVIF_HANDLE
                tv.hItem = hitem
                tv.stateMask = 0xFFFF
                tv.pszText = guard.address + struct_size
                tv.cchTextMax = max_chars
                guard.write(bytes(tv), offset=0)
                self._send_message_timeout(hwnd, TVM_GETITEMW, 0, guard.address, guard)
                raw_tv = guard.read(struct_size, offset=0)
                out_tv = struct_cls.from_buffer_copy(raw_tv)
                raw_text = guard.read(text_bytes, offset=struct_size)
                self._record_success(target_pid)
                return {
                    "text": _decode_utf16_z(raw_text),
                    "state": int(out_tv.state),
                    "children": int(out_tv.cChildren),
                }
        except TimeoutError:
            self._record_timeout(target_pid, leaked_bytes=alloc_size)
            raise

    def read_tabcontrol_item_text(
        self, hwnd: int, index: int, max_chars: int = 512, pid: int | None = None
    ) -> str:
        target_pid = pid if pid is not None else self.get_window_pid(hwnd)
        self._ensure_circuit_closed(target_pid)
        current_arch = self._current_arch_fn()
        target_arch = self._target_arch_fn(target_pid)

        if current_arch != target_arch:
            try:
                resp = self._invoke_helper(
                    target_arch,
                    {
                        "op": "tabcontrol_item_text",
                        "hwnd": hwnd,
                        "pid": target_pid,
                        "index": index,
                        "max_chars": max_chars,
                        "timeout_ms": self.timeout_ms,
                    },
                )
            except TimeoutError:
                self._record_timeout(target_pid, leaked_bytes=0)
                raise
            self._record_success(target_pid)
            return str(resp.get("text", ""))

        struct_cls = TCITEMW_64 if current_arch == "x64" else TCITEMW_32
        struct_size = ctypes.sizeof(struct_cls)
        text_bytes = max_chars * 2
        alloc_size = struct_size + text_bytes
        try:
            with RemoteMemoryGuard(target_pid, alloc_size, api=self._api) as guard:
                tc = struct_cls()
                tc.mask = TCIF_TEXT
                tc.pszText = guard.address + struct_size
                tc.cchTextMax = max_chars
                guard.write(bytes(tc), offset=0)
                self._send_message_timeout(hwnd, TCM_GETITEMW, index, guard.address, guard)
                raw_text = guard.read(text_bytes, offset=struct_size)
                self._record_success(target_pid)
                return _decode_utf16_z(raw_text)
        except TimeoutError:
            self._record_timeout(target_pid, leaked_bytes=alloc_size)
            raise

    def read_header_item_text(
        self, hwnd: int, index: int, max_chars: int = 512, pid: int | None = None
    ) -> str:
        target_pid = pid if pid is not None else self.get_window_pid(hwnd)
        self._ensure_circuit_closed(target_pid)
        current_arch = self._current_arch_fn()
        target_arch = self._target_arch_fn(target_pid)

        if current_arch != target_arch:
            try:
                resp = self._invoke_helper(
                    target_arch,
                    {
                        "op": "header_item_text",
                        "hwnd": hwnd,
                        "pid": target_pid,
                        "index": index,
                        "max_chars": max_chars,
                        "timeout_ms": self.timeout_ms,
                    },
                )
            except TimeoutError:
                self._record_timeout(target_pid, leaked_bytes=0)
                raise
            self._record_success(target_pid)
            return str(resp.get("text", ""))

        struct_cls = HDITEMW_64 if current_arch == "x64" else HDITEMW_32
        struct_size = ctypes.sizeof(struct_cls)
        text_bytes = max_chars * 2
        alloc_size = struct_size + text_bytes
        try:
            with RemoteMemoryGuard(target_pid, alloc_size, api=self._api) as guard:
                hd = struct_cls()
                hd.mask = HDI_TEXT
                hd.pszText = guard.address + struct_size
                hd.cchTextMax = max_chars
                guard.write(bytes(hd), offset=0)
                self._send_message_timeout(hwnd, HDM_GETITEMW, index, guard.address, guard)
                raw_text = guard.read(text_bytes, offset=struct_size)
                self._record_success(target_pid)
                return _decode_utf16_z(raw_text)
        except TimeoutError:
            self._record_timeout(target_pid, leaked_bytes=alloc_size)
            raise

    def read_toolbar_button_text(
        self, hwnd: int, index: int, max_chars: int = 512, pid: int | None = None
    ) -> str:
        target_pid = pid if pid is not None else self.get_window_pid(hwnd)
        self._ensure_circuit_closed(target_pid)
        current_arch = self._current_arch_fn()
        target_arch = self._target_arch_fn(target_pid)

        if current_arch != target_arch:
            try:
                resp = self._invoke_helper(
                    target_arch,
                    {
                        "op": "toolbar_button_text",
                        "hwnd": hwnd,
                        "pid": target_pid,
                        "index": index,
                        "max_chars": max_chars,
                        "timeout_ms": self.timeout_ms,
                    },
                )
            except TimeoutError:
                self._record_timeout(target_pid, leaked_bytes=0)
                raise
            self._record_success(target_pid)
            return str(resp.get("text", ""))

        struct_cls = TBBUTTON_64 if current_arch == "x64" else TBBUTTON_32
        struct_size = ctypes.sizeof(struct_cls)
        text_bytes = max_chars * 2
        alloc_size = struct_size + text_bytes
        try:
            with RemoteMemoryGuard(target_pid, alloc_size, api=self._api) as guard:
                self._send_message_timeout(hwnd, TB_GETBUTTON, index, guard.address, guard)
                btn_raw = guard.read(struct_size, offset=0)
                btn = struct_cls.from_buffer_copy(btn_raw)
                self._send_message_timeout(
                    hwnd, TB_GETBUTTONTEXTW, btn.idCommand, guard.address + struct_size, guard
                )
                raw_text = guard.read(text_bytes, offset=struct_size)
                self._record_success(target_pid)
                return _decode_utf16_z(raw_text)
        except TimeoutError:
            self._record_timeout(target_pid, leaked_bytes=alloc_size)
            raise
