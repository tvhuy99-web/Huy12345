#!/usr/bin/env python3
"""Test real x86/x64 shims against an authenticated, deterministic callback host.
The host deliberately completes only after repeated status queries. This is
protocol/ABI coverage, not a claim that an Android audio device was exercised.
"""
import json
import os
from pathlib import Path
import secrets
import socketserver
import struct
import subprocess
import tempfile
import threading

ROOT = Path(__file__).resolve().parents[1]
RUNTIME = ROOT / 'runtime-nvda'
ASSETS = ROOT / 'app/app/src/main/assets/nvda'
RESULTS = RUNTIME / 'runtime-smoke-results'


class Handler(socketserver.StreamRequestHandler):
    def receive(self):
        header = self.rfile.read(4)
        if len(header) != 4:
            raise EOFError
        length, = struct.unpack('!I', header)
        if not 0 < length <= 65536:
            raise ValueError('frame size')
        data = self.rfile.read(length)
        if len(data) != length:
            raise EOFError
        return json.loads(data)

    def send(self, obj):
        data = json.dumps(obj, separators=(',', ':')).encode()
        self.wfile.write(struct.pack('!I', len(data)) + data)
        self.wfile.flush()

    def handle(self):
        self.connection.settimeout(20)
        states = {}
        skip_pending=False
        try:
            hello = self.receive()
            assert hello.get('token') == self.server.token and hello.get('directProtocol') == 2
            assert hello.get('api') in ('nvda_controller','tolk','sapi','sral','universal_speech','boyctrl','zdsr'), 'Missing shim identity'
            assert hello.get('bits') in (32,64), 'Missing shim bitness'
            self.server.sources.add((hello['api'],hello['bits']))
            self.send(dict(type='ready', version=1, directProtocol=2))
            while True:
                msg = self.receive()
                owner = msg.get('owner', 0)
                seq = msg.get('seq', 0)
                typ = msg.get('type')
                if typ=='direct_voices':
                    voices=[('Winlator Android TTS','vi-VN'),('Lan "A"','vi-VN'),('English B','en-US')]
                    self.wfile.write(struct.pack('!I',len(voices)))
                    for pair in voices:
                        for field in pair:
                            data=field.encode('utf-8')
                            self.wfile.write(struct.pack('!I',len(data))+data)
                    self.wfile.flush()
                    return
                if typ=='direct_skip':
                    assert hello['api']=='sapi' and msg.get('count')==1
                    skip_pending=False
                    self.send(dict(type='direct_result',seq=seq,status='done',skipped=1))
                    continue
                if typ == 'direct_pcm':
                    assert hello['api'] in ('sral','sapi') and msg['text']=='PCM test'
                    if hello['api']=='sapi':assert msg['pitch']==60
                    self.wfile.write(struct.pack('!4I',4,24000,1,16) + bytes([1,2,3,4]))
                    self.wfile.flush()
                    return
                if typ in ('direct_pause','direct_resume'):
                    if hello['api']=='boyctrl' and typ=='direct_pause':
                        assert msg.get('durationMs')==300
                        self.server.timed_pauses.add(hello['bits'])
                    status='done'
                elif typ == 'direct_speak':
                    assert seq > 0 and msg.get('text')
                    if msg['text']=='One. Two.':skip_pending=True
                    self.server.lines.setdefault((hello['api'],hello['bits']),[]).append(msg)
                    if msg.get('text') == 'SAPI Automation activation':
                        self.server.automation_count += 1
                    if msg.get('interrupt'):
                        for key, value in states.items():
                            if key[0] == owner and value[0] in ('queued', 'speaking'):
                                value[0] = 'cancelled'
                    states[owner, seq] = ['queued', 0]
                    status = 'queued'
                elif typ == 'direct_status':
                    if seq:
                        value = states.get((owner, seq))
                        if value is None:
                            status = 'unknown'
                        else:
                            if value[0] in ('queued', 'speaking'):
                                value[1] += 1
                                value[0] = 'done' if value[1] >= 5 and not skip_pending else 'speaking'
                            status = value[0]
                    else:
                        status = 'busy' if any(key[0] == owner and value[0] in ('queued', 'speaking')
                                               for key, value in states.items()) else 'idle'
                elif typ in ('direct_cancel', 'direct_release'):
                    for key, value in states.items():
                        if key[0] == owner and value[0] in ('queued', 'speaking'):
                            value[0] = 'cancelled'
                    status = 'cancelled'
                else:
                    raise AssertionError(typ)
                self.send(dict(type='direct_result', seq=seq, status=status))
        except (EOFError, BrokenPipeError, ConnectionResetError, TimeoutError):
            pass
        except Exception as error:
            self.server.failures.append(repr(error))


def main():
    RESULTS.mkdir(exist_ok=True)
    report = []
    with tempfile.TemporaryDirectory(prefix='winlator-speech-protocol-') as tmp:
        prefix = Path(tmp) / 'prefix'
        env = dict(os.environ, WINEPREFIX=str(prefix), WINEARCH='win64',
                   WINEDEBUG='-all', WINEDLLOVERRIDES='mscoree,mshtml=')
        server = socketserver.ThreadingTCPServer(('127.0.0.1', 0), Handler)
        server.daemon_threads = True
        server.token = secrets.token_hex(32)
        server.failures = []
        server.lines = {}
        server.timed_pauses = set()
        server.automation_count = 0
        server.sources = set()
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            subprocess.run(['wineboot', '-u'], env=env, check=True, timeout=120)
            config = prefix / 'drive_c/winlator-nvda/config'
            config.mkdir(parents=True)
            (config / 'winlator-android-voice.json').write_text(json.dumps(
                dict(enabled=True, version=1, port=server.server_address[1], token=server.token)))
            for arch, bits in (('x64', '64'), ('x86', '32')):
                shim = prefix / 'drive_c/winlator-nvda/shim' / arch
                shim.mkdir(parents=True, exist_ok=True)
                import shutil
                shutil.copyfile(ASSETS / f'winlator-sapi-{arch}.dll', shim / 'winlator-sapi.dll')
                clsid = r'{96749377-3391-11D2-9EE3-00C04F797396}'
                libid = r'{C866CA3A-32F7-11D2-9602-00C04F8EE628}'
                dll_path = r'C:\winlator-nvda\shim' + '\\' + arch + r'\winlator-sapi.dll'
                key = r'HKLM\Software\Classes\CLSID' + '\\' + clsid + r'\InprocServer32'
                tlb_root = r'HKLM\Software\Classes\TypeLib' + '\\' + libid + r'\5.4'
                tlb_key = tlb_root + '\\0\\' + ('win64' if arch == 'x64' else 'win32')
                for k, name, value in ((key, '/ve', dll_path),
                                       (key, 'ThreadingModel', 'Both'),
                                       (r'HKLM\Software\Classes\SAPI.SpVoice\CLSID', '/ve', clsid),
                                       (tlb_root, '/ve', 'Microsoft Speech Object Library'),
                                       (r'HKLM\Software\Classes\CLSID\{5FB7EF7D-DFF4-468A-B6B7-2FCBD188F994}\InprocServer32','/ve',dll_path),
                                       (r'HKLM\Software\Classes\CLSID\{5FB7EF7D-DFF4-468A-B6B7-2FCBD188F994}\InprocServer32','ThreadingModel','Both'),
                                       (tlb_root + r'\FLAGS', '/ve', '0'),
                                       (tlb_key, '/ve', dll_path)):
                    name_args = [name] if name == '/ve' else ['/v', name]
                    subprocess.run(['wine', 'reg', 'add', k, *name_args, '/t', 'REG_SZ', '/d', value, '/f', '/reg:'+bits],
                                   env=env, check=True, timeout=20)
            for arch, compiler, bits in (('x64', 'x86_64-w64-mingw32-gcc', '64'),
                                         ('x86', 'i686-w64-mingw32-gcc', '32')):
                exe = Path(tmp) / f'speech-{arch}.exe'
                subprocess.run([compiler, '-std=c11', '-O2', '-Wall', '-Wextra', '-Werror',
                                '-static', '-static-libgcc', str(RUNTIME / 'speech_protocol_fixture.c'),
                                '-lole32', '-loleaut32', '-luuid', '-o', str(exe)], check=True, timeout=60)
                result = subprocess.run(['wine', str(exe), f'nvdaControllerClient{bits}.dll',
                                         f'Tolk{bits}.dll', f'winlator-sapi-{arch}.dll', f'SRAL{bits}.dll',
                                         f'UniversalSpeech{bits}.dll',f'BoyCtrl{bits}.dll',
                                         'ZDSRAPI_x64.dll' if bits=='64' else 'ZDSRAPI.dll'],
                                        cwd=ASSETS, env=env, capture_output=True, text=True, timeout=60)
                timings = {}
                for line in result.stdout.splitlines():
                    if line.startswith('TIMING '):
                        _, key, value = line.split()
                        timings[key] = float(value)
                report.append(dict(arch=arch, code=result.returncode,
                                   timingUs=timings, timingScope='Wine + simulated callback host; not Android TTS',
                                   stdout=result.stdout, stderr=result.stderr))
                (RESULTS / 'speech-protocol.json').write_text(json.dumps(report, indent=2))
                print(result.stdout + result.stderr, flush=True)
                assert result.returncode == 0, (arch, result.returncode)
                assert len(timings) == 6 and all(v >= 0 for v in timings.values()), timings
            assert not server.failures, server.failures
            assert server.automation_count == 2, server.automation_count
            expected={(api,bits) for api in ('nvda_controller','tolk','sapi','sral','universal_speech','boyctrl','zdsr') for bits in (32,64)}
            assert server.sources == expected, server.sources
            assert server.timed_pauses=={32,64}
            for bits in (32,64):
                lines=server.lines['universal_speech',bits]
                assert ''.join(m['text'] for m in lines)=='a'*2999+'🎲'+'a'*7999
                assert all((m['rate'],m['pitch'],m['volume'])==(63,74,29) for m in lines)
                assert [m['interrupt'] for m in lines]==[True,False,False,False]
                sral={m['text']:m for m in server.lines['sral',bits]}
                named=sral['AB+1']
                assert named['owner']==64 and named['rate']==67 and named['spell'] and named['delayMs']==340
                auto=sral['NVDA separately']
                assert auto['owner']==2 and not {'rate','volume','spell','delayMs'}.intersection(auto)
                assert 'HP: 5 A & B > 2' in sral
                sapi={m['text']:m for m in server.lines['sapi',bits]}
                assert sral['voice selection']['voice']=='Lan "A"'
                assert sapi['SAPI voice selection']['voice']=='English B'
                assert any(m.get('xml') and '<prosody' in m['text'] for m in sral.values())
                assert server.lines['boyctrl',bits][0]['text']=='UTF-8 đ'
                assert 'File dialogue' in sapi
                assert 'HP: 1 2' in sapi and '<Enter>' in sapi and sapi['rate snapshot']['rate']==60
            print('PASS: authenticated NVDA Controller, Tolk, SAPI, SRAL, UniversalSpeech, BoyCtrl and ZDSR for both architectures',flush=True)
        finally:
            subprocess.run(['wineserver', '-k'], env=env, check=False, timeout=15)
            server.shutdown()
            server.server_close()
            thread.join(timeout=5)


if __name__ == '__main__':
    main()
