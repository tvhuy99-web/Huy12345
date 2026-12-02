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
        fixture = subprocess.run(['wine', str(exe)], env=env, stdout=subprocess.PIPE,
                                 stderr=output, text=True, timeout=20, check=True)
        pid = int(fixture.stdout.strip().splitlines()[-1])
        deadline = time.monotonic() + 3
        found = False
        while time.monotonic() < deadline:
            try:
                journal = json.loads((config / 'winlator-diagnostics.json').read_text())
                found = any(row['kind'] == 'native.hook.received' and
                            f'kind=1; pid={pid};' in row['details']
                            for row in journal['events'])
                if found:
                    break
            except (OSError, ValueError, KeyError):
                pass
            time.sleep(.1)
        result.append(dict(arch=arch, pid=pid, receivedByNvda=found))
        (RUNTIME / 'probe-results/native-hook-e2e.json').write_text(json.dumps(result, indent=2))
        assert found, f'{arch}: NVDA did not receive foreground menu event from PID {pid}'
        print(f'PASS: {arch} native menu event reached bundled NVDA from PID {pid}', flush=True)
