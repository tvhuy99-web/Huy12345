# SPDX-License-Identifier: MIT
"""Bounded native event receiver for NVDA, not a second screen reader."""
import collections
import os
import struct
import subprocess
import threading
import time

WIRE = struct.Struct('<IIQQQiiiiI1024s')


class NativeHookReceiver:
    def __init__(self, shim_dir):
        self._closed = threading.Event()
        self._lock = threading.Lock()
        self._events = collections.deque(maxlen=64)
        self._processes = []
        self._threads = []
        for arch in ('x64', 'x86'):
            exe = os.path.join(shim_dir, arch, 'winlator-hook-host.exe')
            dll = os.path.join(shim_dir, arch, 'winlator-native-hooks.dll')
            if not os.path.isfile(exe) or not os.path.isfile(dll):
                continue
            try:
                proc = subprocess.Popen([exe, str(os.getpid()), dll], stdout=subprocess.PIPE,
                                        stderr=subprocess.DEVNULL, creationflags=0x08000000)
            except OSError:
                continue
            self._processes.append(proc)
            thread = threading.Thread(target=self._read, args=(proc,), daemon=True)
            self._threads.append(thread)
            thread.start()

    def _read(self, proc):
        try:
            while not self._closed.is_set():
                data = proc.stdout.read(WIRE.size)
                if len(data) != WIRE.size:
                    return
                typ, pid, hwnd, seq, gen, line, col, start, end, flags, raw = WIRE.unpack(data)
                if typ not in range(1, 7) or not pid or not hwnd:
                    continue
                text = '' if flags & 2 else raw.decode('utf-16-le', errors='replace').split('\0', 1)[0]
                with self._lock:
                    self._events.append((time.monotonic(), typ, pid, hwnd, seq, gen, flags, text))
        except (OSError, ValueError):
            pass

    def drain(self):
        with self._lock:
            events = list(self._events)
            self._events.clear()
        return events

    def close(self):
        self._closed.set()
        for proc in self._processes:
            try:
                proc.terminate()
            except OSError:
                pass
        for thread in self._threads:
            thread.join(timeout=.1)
        with self._lock:
            self._events.clear()
