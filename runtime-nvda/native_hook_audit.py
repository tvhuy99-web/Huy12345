#!/usr/bin/env python3
# SPDX-License-Identifier: MIT
"""Source audit only; actual receipt is required by test_native_hook_delivery."""
import json
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
RUNTIME = ROOT / 'runtime-nvda'
RESULTS = RUNTIME / 'runtime-smoke-results'


def main():
    manager = (RUNTIME / 'winlator_native_hooks.c').read_text()
    host = (RUNTIME / 'native_hook_host.c').read_text()
    plugin = (RUNTIME / 'winlatorStartup.py').read_text()
    receiver = (RUNTIME / 'native_hook_receiver.py').read_text()
    deploy = (ROOT / 'app/app/src/main/java/com/winlator/accessibility/NvdaController.java').read_text()
    checks = {
        'producerSharedChannel': 'OpenFileMappingW' in manager,
        'foregroundReceiver': 'CreateFileMappingW' in host and 'GetForegroundWindow' in host,
        'sameBitness': 'self_wow==target_wow' in host,
        'boundedReceiver': 'deque(maxlen=64)' in receiver,
        'nvdaConsumer': '_poll_native_hooks' in plugin and 'native.hook.received' in plugin,
        'deployedHosts': all(f'winlator-hook-host-{arch}.exe' in deploy for arch in ('x64', 'x86')),
    }
    RESULTS.mkdir(exist_ok=True)
    (RESULTS / 'native-hook-delivery.json').write_text(json.dumps(
        dict(checks, endToEndNvdaDeliveryVerified=False,
             note='Static checks only. See probe-results/native-hook-e2e.json for actual receipt.'), indent=2))
    print(json.dumps(checks, indent=2), flush=True)
    assert all(checks.values()), checks


if __name__ == '__main__':
    main()
