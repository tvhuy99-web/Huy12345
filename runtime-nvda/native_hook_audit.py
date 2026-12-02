#!/usr/bin/env python3
# SPDX-License-Identifier: MIT
"""Audit the native hook delivery chain; do not equate DLL exports with NVDA delivery."""
import json
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
RUNTIME = ROOT / 'runtime-nvda'
RESULTS = RUNTIME / 'runtime-smoke-results'
SYMBOL = 'winlator_native_hooks_poll_event'


def main():
    manager = (RUNTIME / 'winlator_native_hooks.c').read_text()
    plugin = (RUNTIME / 'winlatorStartup.py').read_text()
    deploy = (ROOT / 'app/app/src/main/java/com/winlator/accessibility/NvdaController.java').read_text()
    consumers = []
    for base in (RUNTIME, ROOT / 'runtime-accessibility', ROOT / 'app/app/src/main/java'):
        for path in base.rglob('*'):
            if path.suffix not in ('.c', '.h', '.cpp', '.py', '.java', '.kt'):
                continue
            if path.name.startswith(('test_', 'native_hook_audit', 'runtime_load_fixture')):
                continue
            if path.name in ('winlator_native_hooks.c', 'winlator_native_hooks.h'):
                continue
            if SYMBOL in path.read_text(encoding='utf-8', errors='replace'):
                consumers.append(path.relative_to(ROOT).as_posix())
    report = {
        'nativeHookDllDeployed': 'winlator-native-hooks-x64.dll' in deploy and 'winlator-native-hooks-x86.dll' in deploy,
        'producerUsesProcessLocalRing': 'static WinlatorHookEvent g_ring' in manager,
        'installTargetsCallingThread': 'DWORD tid = GetCurrentThreadId()' in manager,
        'productionPollConsumers': consumers,
        'nvdaPluginReferencesPoll': SYMBOL in plugin,
        'endToEndNvdaDeliveryVerified': False,
        'note': 'Static source audit only. No cross-process IPC or actual NVDA receipt is demonstrated by a DLL load test. A future explicit end-to-end fixture must establish delivery.'
    }
    RESULTS.mkdir(exist_ok=True)
    (RESULTS / 'native-hook-delivery.json').write_text(json.dumps(report, indent=2))
    print(json.dumps(report, indent=2), flush=True)
    if not consumers:
        print('::warning::Native menu/edit/Scintilla hook producer has no production poll consumer; NVDA delivery is NOT verified.')


if __name__ == '__main__':
    main()
