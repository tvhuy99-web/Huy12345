"""Bounded native event receiver for NVDA, not a second screen reader."""
import collections
import mmap
import os
import struct
import subprocess
import threading
import time

WIRE = struct.Struct('<IIQQQiiiiI1024s')
PAUSE_SLOT = struct.Struct('<IIII')
PAUSE_SLOTS = 8


class NativeHookReceiver:
    def __init__(self, shim_dir):
        self._closed = threading.Event()
        self._lock = threading.Lock()
        self._events = collections.deque(maxlen=64)
        self._processes = []
        self._architectures = {}
        self._diagnostic_epoch = ''
        self._diagnostic_counts = {}
        self._threads = []
        self._pause_lock = threading.Lock()
        self._pause_slots = {}
        self._pause_generation = 0
        # Create the shared table before starting either architecture's host.
        # No filesystem polling or global disable flag is needed.
        self._pause_map = mmap.mmap(-1, PAUSE_SLOTS * PAUSE_SLOT.size,
                                    tagname='Local\\WinlatorA11yClose-' + str(os.getpid()))
        self._pause_map[:] = bytes(PAUSE_SLOTS * PAUSE_SLOT.size)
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
            self._architectures[arch] = proc
            thread = threading.Thread(target=self._read, args=(proc, arch), daemon=True)
            self._threads.append(thread)
            thread.start()

    def suspend_target(self, pid, timeout=.6):
        """Quiesce injected hooks in just this process before entering a modal loop."""
        if not 0 < pid <= 0xffffffff:
            return False
        with self._pause_lock:
            if self._closed.is_set():
                return False
            new = pid not in self._pause_slots
            if new:
                used = {slot for slot, _ in self._pause_slots.values()}
                slot = next((i for i in range(PAUSE_SLOTS) if i not in used), None)
                if slot is None:
                    return False
                self._pause_generation = self._pause_generation % 0x7fffffff + 1
                generation = self._pause_generation
                at = slot * PAUSE_SLOT.size
                PAUSE_SLOT.pack_into(self._pause_map, at, 0, generation, 0, 0)
                struct.pack_into('<I', self._pause_map, at, pid)
                self._pause_slots[pid] = (slot, generation)
            else:
                slot, generation = self._pause_slots[pid]
                at = slot * PAUSE_SLOT.size
            deadline = time.monotonic() + timeout
            while True:
                _, _, x86, x64 = PAUSE_SLOT.unpack_from(self._pause_map, at)
                acks = {'x86': x86, 'x64': x64}
                if all(proc.poll() is not None or acks[arch] == generation
                       for arch, proc in self._architectures.items()):
                    with self._lock:
                        self._events = collections.deque(
                            (event for event in self._events if event[2] != pid), maxlen=64)
                    return True
                if time.monotonic() >= deadline:
                    if new:
                        self._resume_locked(pid)
                    return False
                time.sleep(.005)

    def _resume_locked(self, pid):
        entry = self._pause_slots.pop(pid, None)
        if entry is not None:
            # Clear pid first. A late ack for this generation cannot ack a
            # later pause because the next request uses a different generation.
            struct.pack_into('<I', self._pause_map, entry[0] * PAUSE_SLOT.size, 0)

    def resume_target(self, pid):
        with self._pause_lock:
            self._resume_locked(pid)

    def configure_diagnostics(self, epoch):
        with self._lock:
            if self._diagnostic_epoch != epoch:
                self._diagnostic_epoch = epoch
                self._diagnostic_counts.clear()

    def diagnostic_snapshot(self):
        with self._lock:
            if not self._diagnostic_epoch:
                return {'enabled': False}
            return {'enabled': True, 'queued': len(self._events), 'hosts': {
                arch: {'state': 'missing_or_start_failed'} if arch not in self._architectures else {
                    'state': 'running' if self._architectures[arch].poll() is None else 'exited',
                    'exitCode': self._architectures[arch].returncode,
                    'counts': dict(self._diagnostic_counts.get(arch, {}))}
                for arch in ('x64', 'x86')}}

    def _read(self, proc, arch):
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
                    if self._diagnostic_epoch:
                        counts = self._diagnostic_counts.setdefault(arch, {})
                        counts[str(typ)] = counts.get(str(typ), 0)+1
                        if len(self._events) == self._events.maxlen:
                            counts['queueDrops'] = counts.get('queueDrops', 0)+1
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
        with self._pause_lock:
            self._pause_slots.clear()
            self._pause_map.close()
