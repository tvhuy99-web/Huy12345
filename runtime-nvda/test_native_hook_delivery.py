# SPDX-License-Identifier: MIT
"""Require an actual native event received by bundled NVDA across processes."""
import json
from pathlib import Path
import subprocess
import time

RUNTIME = Path(__file__).resolve().parent


def exercise_native_hook_delivery(env, prefix, output):
    config = prefix / 'drive_c/winlator-nvda/config'
    result = []
    for arch, compiler in (('x64', 'x86_64-w64-mingw32-gcc'), ('x86', 'i686-w64-mingw32-gcc')):
        exe = prefix / f'native-hook-fixture-{arch}.exe'
        subprocess.run([compiler, '-std=c11', '-O2', '-Wall', '-Wextra', '-Werror',
                        '-static', '-static-libgcc', str(RUNTIME / 'native_hook_fixture.c'),
                        '-o', str(exe)], check=True, timeout=60)
        # Xvfb has no window manager. Give the actual foreground fixture X focus
        # before expecting same-bitness hook delivery; never synthesize journal events.
        pid_path = prefix / f'native-hook-pid-{arch}.txt'
        found = False
        edit_found = False
        pid = 0
        with pid_path.open('w') as captured:
            fixture = subprocess.Popen(['wine', str(exe)], env=env, stdout=captured,
                                       stderr=output, text=True)
            try:
                deadline = time.monotonic() + 15
                focused = False
                while time.monotonic() < deadline:
                    lines = pid_path.read_text(errors='replace').strip().splitlines()
                    if lines and lines[-1].isdigit():
                        pid = int(lines[-1])
                    if not focused:
                        windows = subprocess.run(['xdotool','search','--onlyvisible','--name',
                                                  '^Winlator native hook fixture$'], env=env,
                                                 text=True, capture_output=True, timeout=3)
                        if windows.returncode == 0 and windows.stdout.strip():
                            subprocess.run(['xdotool','windowfocus','--sync',windows.stdout.splitlines()[-1]],
                                           env=env, stdout=output, stderr=output, timeout=5, check=True)
                            focused = True
                    if pid:
                        try:
                            journal = json.loads((config / 'winlator-diagnostics.json').read_text())
                            found = found or any(row['kind'] == 'native.hook.received' and
                                        f'kind=1; pid={pid};' in row['details']
                                        for row in journal['events'])
                            edit_found = edit_found or any(row['kind'] == 'native.hook.received' and
                                        f'kind=3; pid={pid};' in row['details']
                                        for row in journal['events'])
                        except (OSError, ValueError, KeyError):
                            pass
                    if (found and edit_found) or fixture.poll() is not None:
                        break
                    time.sleep(.1)
                assert fixture.wait(timeout=10) == 0, (arch, 'native fixture exited abnormally')
            finally:
                if fixture.poll() is None:
                    fixture.terminate()
                    fixture.wait(timeout=5)
        result.append(dict(arch=arch, pid=pid, receivedByNvda=found, editReceivedByNvda=edit_found))
        (RUNTIME / 'probe-results/native-hook-e2e.json').write_text(json.dumps(result, indent=2))
        assert found, f'{arch}: NVDA did not receive foreground menu event from PID {pid}'
        print(f'PASS: {arch} native menu event reached bundled NVDA from PID {pid}', flush=True)
        assert edit_found, f'{arch}: NVDA did not receive queued Edit caret event from PID {pid}'
        print(f'PASS: {arch} native Edit caret event reached bundled NVDA from PID {pid}', flush=True)
