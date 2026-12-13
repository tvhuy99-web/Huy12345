#!/usr/bin/env python3
"""Run the bundled NVDA itself in Wine; save evidence rather than assuming speech."""
import argparse
import array
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import time
import traceback
import zipfile
import wave
from test_touch import exercise
from test_native_hook_delivery import exercise_native_hook_delivery

ROOT = Path(__file__).resolve().parents[1]


def exercise_diagnostic_switch(config, logs):
    policy = config / 'winlator-diagnostic-control.txt'
    journal = config / 'winlator-diagnostics.json'
    def publish(value):
        temporary = policy.with_suffix('.tmp')
        temporary.write_text(value + '\n', encoding='ascii')
        os.replace(temporary, policy)
    def wait_for(check):
        deadline = time.monotonic()+8
        while time.monotonic()<deadline:
            try:
                if check():return
            except (OSError, ValueError, KeyError):
                pass
            time.sleep(.1)
        raise AssertionError('Diagnostic switch did not reach expected state')
    if journal.exists():
        shutil.copyfile(journal,logs/'tool-diagnostics-before-switch.json')
    publish('off '+'b'*32)
    wait_for(lambda:not journal.exists() and json.loads((config/'winlator-key-status.json').read_text())['diagnosticEpoch']=='b'*32 and not json.loads((config/'winlator-key-status.json').read_text())['diagnosticEnabled'])
    start = json.loads((config/'winlator-key-status.json').read_text())['heartbeat']
    wait_for(lambda:json.loads((config/'winlator-key-status.json').read_text())['heartbeat']>start)
    time.sleep(.7)
    assert not journal.exists(), 'Journal was recreated while logging was disabled'
    assert not (config/('winlator-fault-'+'b'*32+'.log')).exists()
    publish('on '+'c'*32)
    state = json.loads((config/'winlator-key-status.json').read_text())
    temporary = config/'winlator-command.tmp'
    temporary.write_text(json.dumps(dict(version=1, session=state['session'], id='c'*32,
                                         created=time.time(), action='diagnostic_policy', text='')))
    os.replace(temporary, config/'winlator-command.json')
    wait_for(lambda:json.loads(journal.read_text())['epoch']=='c'*32 and json.loads((config/'winlator-key-status.json').read_text())['diagnosticEpoch']=='c'*32 and json.loads((config/'winlator-key-status.json').read_text())['diagnosticEnabled'])
    print('PASS: disabling diagnostics stops guest journal writes while key heartbeat stays live; enabling starts a fresh epoch',flush=True)


def probe():
    wine = '/usr/lib/wine/wine64'
    with tempfile.TemporaryDirectory(prefix='nvda-wine-probe-') as prefix:
        prefix = Path(prefix)
        env = dict(os.environ, WINEPREFIX=str(prefix), WINEARCH='win64', WINEDEBUG='-all', WINEDLLOVERRIDES='mscoree,mshtml=')
        logs = ROOT / 'runtime-nvda/probe-results'
        logs.mkdir(parents=True, exist_ok=True)
        with (logs / 'wine.log').open('w') as output:
            subprocess.run([wine, 'wineboot', '-u'], env=env, stdout=output, stderr=output, timeout=90, check=True)
            subprocess.run([wine,'reg','add',r'HKCU\Software\Wine\Drivers','/v','Audio','/t','REG_SZ','/d','pulse','/f'],
                           env=env,stdout=output,stderr=output,timeout=15,check=True)
            subprocess.run(['pactl','load-module','module-null-sink','sink_name=nvda_test'],check=True,stdout=output)
            subprocess.run(['pactl','set-default-sink','nvda_test'],check=True)
            recording=(logs/'voice.raw').open('wb')
            recorder=subprocess.Popen(['parec','--device=nvda_test.monitor','--format=s16le','--rate=22050','--channels=1'],stdout=recording,stderr=output)
            folder = prefix / 'drive_c/winlator-nvda'
            manifest = json.loads((ROOT / 'app/app/src/main/assets/nvda/manifest.json').read_text())
            runtime = 'runtime-' + manifest['version'] + '-' + manifest['archiveSha256'][:12]
            with zipfile.ZipFile(ROOT / 'app/app/src/main/assets/nvda/nvda-portable.zip') as archive:
                archive.extractall(folder / runtime)
            config = folder / 'config'
            plugin = config / 'addons/winlatorStartup/globalPlugins'
            plugin.mkdir(parents=True)
            (config / 'winlator-diagnostic-control.txt').write_text('on ' + 'a'*32 + '\n', encoding='ascii')
            shutil.copyfile(ROOT / 'runtime-nvda/default.ini', config / 'nvda.ini')
            shutil.copyfile(ROOT / 'runtime-nvda/winlatorStartup.py', plugin / 'winlatorStartup.py')
            addon_lib = config / 'addons/winlatorStartup/lib'
            addon_lib.mkdir(parents=True, exist_ok=True)
            for helper_name in (
                'winlator_safe_query.py', 'win32_xproc.py', 'win32_listview.py', 'win32_treeview.py',
                'win32_common_controls.py', 'win32_labels.py', 'win32_menu.py', 'win32_dialogs.py',
                'nvda_object_browser.py', 'nvda_navigator.py', 'nvda_native_overlay.py',
                'nvda_focus_speech.py', 'winlator_shell.py', 'native_hook_receiver.py',
            ):
                src_helper = ROOT / 'runtime-nvda' / helper_name
                if src_helper.is_file():
                    shutil.copyfile(src_helper, addon_lib / helper_name)
            for arch in ('x64', 'x86'):
                shim = folder / 'shim' / arch
                shim.mkdir(parents=True, exist_ok=True)
                for asset, dest in ((f'winlator-hook-host-{arch}.exe', 'winlator-hook-host.exe'),
                                    (f'winlator-native-hooks-{arch}.dll', 'winlator-native-hooks.dll')):
                    shutil.copyfile(ROOT / 'app/app/src/main/assets/nvda' / asset, shim / dest)
            shutil.copyfile(ROOT / 'runtime-nvda/manifest.ini', plugin.parent / 'manifest.ini')
            synth = plugin.parent / 'synthDrivers'; synth.mkdir()
            shutil.copyfile(ROOT / 'runtime-nvda/winlatorAndroid.py', synth / 'winlatorAndroid.py')
            guard = config / 'addons/winlatorTestGuard/globalPlugins'
            guard.mkdir(parents=True)
            shutil.copyfile(ROOT / 'runtime-nvda/test_no_injection_plugin.py', guard / 'winlatorTestGuard.py')
            (guard.parent / 'manifest.ini').write_text('name = winlatorTestGuard\nsummary = "CI injection guard"\n'
                'description = "CI only"\nauthor = "Winlator tests"\nversion = 1.0\n'
                'minimumNVDAVersion = 2026.1\nlastTestedNVDAVersion = 2026.3\n')
            launcher = prefix / 'drive_c/windows/nvda-launcher.exe'
            shutil.copyfile(ROOT / 'app/app/src/main/assets/nvda/nvda-launcher.exe', launcher)
            shutil.copyfile(ROOT / 'runtime-nvda/wfm/.source/libcdio.dll', prefix / 'drive_c/windows/libcdio.dll')
            log = folder / 'nvda.log'
            process = subprocess.Popen([wine, str(launcher), 'probe', runtime], env=env, stdout=output, stderr=output)
            deadline = time.monotonic() + 45
            ready = False
            while time.monotonic() < deadline:
                state = config / 'winlator-status.json'
                if state.exists():
                    data = json.loads(state.read_text())
                    ready = data.get('state') == 'ready'
                    if ready: break
                if process.poll() is not None: break
                time.sleep(.5)
            touch = False
            native_hooks = False
            if ready:
                try:
                    exercise_native_hook_delivery(env, prefix, output)
                    native_hooks = True
                except Exception as error:
                    print('NVDA native hook integration failed: ' + str(error), flush=True)
                    traceback.print_exc()
                try:
                    exercise_diagnostic_switch(config, logs)
                    exercise(wine, env, prefix, log, output)
                    touch = True
                except Exception as error:
                    print('NVDA touch integration failed: ' + str(error), flush=True)
                    traceback.print_exc()
            time.sleep(3 if ready else .1)
            recorder.terminate();recorder.wait(timeout=10);recording.close()
            pcm=(logs/'voice.raw').read_bytes()
            samples=array.array('h');samples.frombytes(pcm[:len(pcm)//2*2])
            audible=any(abs(sample)>100 for sample in samples)
            with wave.open(str(logs/'voice.wav'),'wb') as voice:
                voice.setnchannels(1);voice.setsampwidth(2);voice.setframerate(22050);voice.writeframes(pcm)
            (logs/'voice.raw').unlink()
            if log.exists(): shutil.copyfile(log, logs / 'nvda.log')
            journal=config/'winlator-diagnostics.json'
            if journal.exists():
                shutil.copyfile(journal,logs/'tool-diagnostics.json')
                if not touch:
                    for event in json.loads(journal.read_text()).get('events',[]):
                        if event['kind'].startswith(('accessibility.', 'uia.')) or event['kind'] in ('key.error','feedback.error'):
                            print('DIAGNOSTIC '+json.dumps(event,ensure_ascii=False),flush=True)
            for index, crash in enumerate(prefix.glob('drive_c/users/*/AppData/Roaming/nvda.log')):
                shutil.copyfile(crash, logs / f'bootstrap-{index}.log')
                print('NVDA bootstrap error:\n' + crash.read_text(errors='replace')[-20000:],flush=True)
            subprocess.run([wine,str(launcher),'diagnose'],env=env,stdout=output,stderr=output,timeout=15)
            for name in ['stdio.txt','windows.txt']:
                path=folder / name
                if path.exists():
                    shutil.copyfile(path,logs / name)
                    print(name + ':\n' + path.read_text(errors='replace')[-16000:],flush=True)
            initialized=log.exists() and 'NVDA initialized' in log.read_text(errors='replace')
            speechDriver=log.exists() and 'Loaded synthDriver espeak' in log.read_text(errors='replace')
            audit_path=logs/'runtime-audit.json'
            audit=json.loads(audit_path.read_text()).get('cases',[]) if audit_path.exists() else []
            audit_summary={status:sum(row['status']==status for row in audit) for status in ('pass','limited','fail')}
            result = {'runtimeAudit':audit_summary, 'runtimeAuditRequiredPassed':bool(audit) and not any(row['required'] and row['status']=='fail' for row in audit), 'nvda': '2026.3', 'ready': ready, 'initialized':initialized, 'espeak':speechDriver, 'audioSignal': audible, 'touchNavigation': touch, 'nativeHookDelivery': native_hooks, 'androidSpeechBridge': touch, 'returnCode': process.poll(),
                      'note': 'Wine on Linux is a compatibility probe, not a Winlator device test.'}
            (logs / 'result.json').write_text(json.dumps(result, indent=2))
            print(json.dumps(result, indent=2), flush=True)
            output.flush()
            print((logs / 'wine.log').read_text(errors='replace')[-20000:], flush=True)
            if log.exists():
                lines = log.read_text(errors='replace').splitlines()
                print('\n'.join(lines[-65:]), flush=True)
            subprocess.run([wine, str(launcher), 'stop', runtime], env=env, stdout=output, stderr=output, timeout=15, check=True)
            production_ready = False
            try:
                if ready and initialized and speechDriver and audible and touch and native_hooks:
                    state = config / 'winlator-status.json'
                    previous = data.get('session')
                    state.unlink(missing_ok=True)
                    subprocess.run([wine, str(launcher), 'start', runtime], env=env, stdout=output, stderr=output, timeout=15, check=True)
                    deadline = time.monotonic() + 45
                    while time.monotonic() < deadline:
                        try:
                            current = json.loads(state.read_text())
                            if current.get('state') == 'ready' and current.get('session') and current['session'] != previous:
                                production_ready = True
                                break
                        except (OSError, ValueError):
                            pass
                        time.sleep(.25)
                    print('Production launcher start ready:', production_ready, flush=True)
            finally:
                subprocess.run([wine, str(launcher), 'stop', runtime], env=env, stdout=output, stderr=output, timeout=15)
                subprocess.run(['/usr/lib/wine/wineserver', '-k'], env=env, timeout=15)
            result['productionStartReady'] = production_ready
            (logs / 'result.json').write_text(json.dumps(result, indent=2))
            return ready and initialized and speechDriver and audible and touch and native_hooks and production_ready


if __name__ == '__main__':
    parser=argparse.ArgumentParser();parser.add_argument('--require-ready',action='store_true');args=parser.parse_args()
    passed=probe()
    if args.require_ready and not passed: raise SystemExit('NVDA compatibility probe failed; inspect result.json and the failing integration assertion')
