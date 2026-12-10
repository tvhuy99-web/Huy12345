#!/usr/bin/env python3
"""Require x86/x64 runtime DLL load and export checks; record Wine API baseline.
This is a loader smoke test, not proof of SAPI/TTS or native hook semantics.
"""
import json
import os
from pathlib import Path
import struct
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[1]
RUNTIME = ROOT / 'runtime-nvda'
ASSETS = ROOT / 'app/app/src/main/assets/nvda'
RESULTS = RUNTIME / 'runtime-smoke-results'


def exports(definition):
    return [line.split()[0] for line in (RUNTIME / definition).read_text().splitlines()
            if line.strip() and line.strip() != 'EXPORTS']


def machine(path):
    with path.open('rb') as f:
        assert f.read(2) == b'MZ', path
        f.seek(0x3c)
        f.seek(struct.unpack('<I', f.read(4))[0])
        assert f.read(4) == b'PE\0\0', path
        return struct.unpack('<H', f.read(2))[0]


def main():
    RESULTS.mkdir(exist_ok=True)
    report = []
    with tempfile.TemporaryDirectory(prefix='winlator-runtime-smoke-') as tmp:
        env = dict(os.environ, WINEPREFIX=str(Path(tmp) / 'prefix'), WINEARCH='win64',
                   WINEDEBUG='-all', WINEDLLOVERRIDES='mscoree,mshtml=')
        try:
            subprocess.run(['wineboot', '-u'], env=env, check=True, timeout=120)
            for arch, compiler, expected in (
                ('x64', 'x86_64-w64-mingw32-gcc', 0x8664),
                ('x86', 'i686-w64-mingw32-gcc', 0x014c),
            ):
                fixture = Path(tmp) / f'load-{arch}.exe'
                subprocess.run([compiler, '-std=c11', '-O2', '-Wall', '-Wextra', '-Werror',
                                '-static', '-static-libgcc', str(RUNTIME / 'runtime_load_fixture.c'),
                                '-o', str(fixture)], check=True, timeout=60)
                bits = '64' if arch == 'x64' else '32'
                specs = {
                    f'nvdaControllerClient{bits}.dll': exports('nvdaControllerClient.def'),
                    f'BoyCtrl{bits}.dll': exports('BoyCtrl.def'),
                    f'Tolk{bits}.dll': exports('Tolk.def'),
                    f'SAAPI{bits}.dll': exports('SAAPI.def'),
                    f'dolapi{bits}.dll': exports('dolapi.def'),
                    f'UniversalSpeech{bits}.dll': exports('UniversalSpeech.def'),
                    f'SRAL{bits}.dll': exports('SRAL.def'),
                    ('pctkusr64.dll' if arch == 'x64' else 'pctkusr.dll'): exports('pctkusr.def'),
                    f'winlator-jaws-{arch}.dll': exports('jaws_bridge.def'),
                    f'winlator-windoweyes-{arch}.dll': exports('windoweyes_bridge.def'),
                    ('ZDSRAPI_x64.dll' if arch == 'x64' else 'ZDSRAPI.dll'): exports('ZDSRAPI.def'),
                    f'winlator-sapi-{arch}.dll': exports('sapi_bridge.def'),
                    f'winlator-compat-{arch}.dll': [],
                    f'winlator-uia-notif-{arch}.dll': exports('native_uia_notification.def'),
                    f'winlator-native-hooks-{arch}.dll': [
                        'winlator_native_hooks_install', 'winlator_native_hooks_install_thread', 'winlator_native_hooks_uninstall',
                        'winlator_native_hooks_poll_event', 'winlator_native_hooks_notify_focus_change',
                        'winlator_native_hooks_get_focus_gen'],
                }
                for name, required in specs.items():
                    assert machine(ASSETS / name) == expected, name
                    result = subprocess.run(['wine', str(fixture), name, *required],
                                            env=env, cwd=ASSETS, timeout=30,
                                            text=True, capture_output=True)
                    report.append(dict(arch=arch, dll=name, requiredExports=required,
                                       returnCode=result.returncode, stdout=result.stdout,
                                       stderr=result.stderr))
                    (RESULTS / 'dll-load.json').write_text(json.dumps(report, indent=2))
                    print(result.stdout + result.stderr, flush=True)
                    assert result.returncode == 0, (arch, name, result.returncode)
                helper = ASSETS / f'winlator-xproc-{arch}.exe'
                assert machine(helper) == expected, helper
                host = ASSETS / f'winlator-hook-host-{arch}.exe'
                assert machine(host) == expected, host
                probe = RUNTIME / 'probe-results' / f'winlator-api-probe-{arch}.exe'
                assert machine(probe) == expected, probe
                result = subprocess.run(['wine', str(probe)], env=env, timeout=60,
                                        text=True, capture_output=True)
                (RESULTS / f'windows-api-{arch}.json').write_text(result.stdout)
                (RESULTS / f'windows-api-{arch}.stderr').write_text(result.stderr)
                assert result.returncode == 0, result.stderr
                baseline = json.loads(result.stdout)
                assert isinstance(baseline, dict) and baseline.get('com_probes'), baseline
                print(f'{arch}: recorded Wine API baseline', flush=True)
        finally:
            subprocess.run(['wineserver', '-k'], env=env, check=False, timeout=15)
    print(f'{len(report)} runtime DLLs loaded with all required named exports')


if __name__ == '__main__':
    main()
