#!/usr/bin/env python3
"""Exercise production diagnostic methods without requiring NVDA/Wine for these unit checks."""
import ast
from collections import deque
from pathlib import Path
import json
import time
import types
import unittest
from unittest.mock import patch
import threading
import ctypes
from ctypes import wintypes
import os
import re
import traceback
import sys
import tempfile

for script in sorted(Path(__file__).parent.glob('*.py')):
    compile(script.read_bytes(), str(script), 'exec')
print('PASS: all runtime-nvda Python sources compile', flush=True)

source = ast.parse(Path(__file__).with_name('winlatorStartup.py').read_text())
plugin = next(node for node in source.body if isinstance(node, ast.ClassDef) and node.name == 'GlobalPlugin')
names = {'_read_swipe_slot', '_serve_keys', '_queue_row_probe', '_row_loop', '_probe_game_row', '_accept_game_row', 'event_reorder', 'event_selectionWithin', '_prepare_swipe', '_commit_swipe', '_execute', '_read_request', '_log_request', '_write', '_diagnostic_loop', '_wake_diagnostics', '_read_diagnostic_policy', '_diagnostic_summary', '_trace_context', '_refresh_diagnostic_policy', '_enable_fault_log', '_close_fault_log', '_trace', '_flush_diagnostics', '_spoke', '_reply', '_key_loop', '_execute_key_on_gui', '_foreign_foreground', '_check_pending_key', '_key_cancelled', '_clean_key_cancellations', '_wfm_start', '_wfm_poll', '_close_window', '_finish_close_hook_pause', '_close_poll', '_close_confirmation_poll', '_close_dialog_feedback', '_restore_launcher_if_orphaned', '_shell_feedback', 'chooseNVDAObjectOverlayClasses', '_trace_error', '_remember_external_key', '_external_feedback', '_game_observation_current', '_game_list_feedback', '_game_natural', '_say_game_change', '_schedule_game_observation', '_run_game_observation', '_game_event', 'event_valueChange', 'event_gainFocus', '_window_feedback', '_announce_feedback', '_observe_launches', '_finish_launch_watch', '_observe_foreground_busy', '_clear_busy_watch'}
methods = [node for node in plugin.body if isinstance(node, ast.FunctionDef) and node.name in names]
namespace = dict(threading=threading, game_list_sample=lambda identity, **kwargs:None, time=time, deque=deque, ctypes=ctypes, wintypes=wintypes, os=os, re=re, traceback=traceback, json=json, native_focus_identity=lambda:(77,123,88), shortcut_action=lambda text: 'close_window' if text=='alt+f4' else text)
helpers = [node for node in source.body if isinstance(node, ast.FunctionDef) and node.name in {'control_family', 'native_window_text', 'recover_legacy_text', 'dialog_brief', 'focus_native_control', 'native_edit_text', 'native_tab_targets', 'active_editable_prompt', 'send_targeted_edit', 'game_content_change', 'game_list_sample', 'window_class', 'foreground_is_orphaned', 'shell_feedback_text', 'shell_action', 'observed_process_activity', 'window_is_responsive', '_progress_milestone', '_busy_progress_milestone'}]
exec(compile(ast.fix_missing_locations(ast.Module(body=[node for node in source.body if isinstance(node, ast.ClassDef) and node.name == 'IoCounters']+helpers+[ast.ClassDef(name='Trace', bases=[], keywords=[], body=methods, decorator_list=[])], type_ignores=[])), '<production diagnostics>', 'exec'), namespace)


class DiagnosticTests(unittest.TestCase):
    def setUp(self):
        old=namespace['game_list_sample']
        self.addCleanup(lambda:namespace.__setitem__('game_list_sample',old))
        namespace['game_list_sample']=lambda identity, **kwargs:None

    def subject(self):
        obj = namespace['Trace']()
        obj._diagnosticEvents = deque(); obj._diagnosticCharacters = 0
        obj._diagnosticSequence = 0; obj._diagnosticDirty = False; obj._diagnosticFlush = 0
        obj._diagnosticLock=threading.RLock(); obj._closed=False
        obj._diagnosticEnabled=True;obj._diagnosticEpoch='a'*32;obj._faultFile=None
        obj._diagnosticContext=None;obj._lastInventory=None
        obj._requestLock=threading.RLock();obj._pendingGuiKey=None;obj._latestKeyId=None;obj._wfmPending=None;obj._preparedSwipes=deque(maxlen=4)
        obj._key_cancelled=lambda request: False;obj._clean_key_cancellations=lambda: None
        obj._session = 'a'*32; obj._controlSpeech = 0; obj._speechText = ''; obj._lastContent = ''
        obj._bridgeSpeech=0;obj._lastNaturalSpeech=0;obj._naturalSpeechFocus=None;obj._externalKeys=deque(maxlen=128)
        obj._naturalSpeechOwner=None;obj._observedExternalKeys=deque(maxlen=128)
        obj._lastSpeech=0
        obj._lastDialog=None;obj._feedbackSerial=0;obj._unchangedCount=0;obj._unchangedFocus=None;obj._launchWatch={};obj._busyWatch=None
        obj._protected_focus = lambda: False
        obj.saved = []
        obj._write = lambda name, data: obj.saved.append((name, data))
        return obj

    def test_off_exits_worker_and_requires_explicit_wake(self):
        obj = self.subject()
        obj._diagnosticThread = None
        obj._diagnosticStop = threading.Event()
        obj._enable_fault_log = lambda: None
        obj._diagnostic_summary = lambda: obj._trace('sample', 'active')
        obj._diagnosticWriteLock = threading.RLock()
        del obj._write
        def wait_for(predicate):
            deadline = time.monotonic()+3
            while not predicate():
                self.assertLess(time.monotonic(), deadline)
                time.sleep(.01)
        with tempfile.TemporaryDirectory() as path:
            obj._config = path
            policy = Path(path)/'winlator-diagnostic-control.txt'
            journal = Path(path)/'winlator-diagnostics.json'
            try:
                for digit in ('b','d'):
                    policy.write_text('on '+digit*32)
                    self.assertIsNone(obj._diagnosticThread)
                    self.assertFalse(journal.exists())
                    obj._wake_diagnostics()
                    wait_for(journal.exists)
                    self.assertEqual(json.loads(journal.read_text())['epoch'],digit*32)
                    policy.write_text('off '+'e'*32)
                    wait_for(lambda: obj._diagnosticThread is None)
                    self.assertFalse(obj._diagnosticEnabled)
                    self.assertFalse(journal.exists())
                    self.assertFalse(obj._diagnosticEvents)
                    self.assertFalse(obj._write(journal.name,dict(epoch=digit*32)))
                    self.assertFalse(journal.exists())
                    self.assertFalse(Path(str(journal)+'.tmp').exists())
            finally:
                obj._diagnosticStop.set()
                worker = obj._diagnosticThread
                if worker is not None: worker.join(2)

    def test_disabled_game_exit_no_json_no_exit_code_query_no_false_log_notice(self):
        obj=self.subject()
        obj._diagnosticEnabled=False
        spoken=[]
        obj._control_message=spoken.append
        watch=dict(pid=12,name='Game.exe',root=77,started=time.monotonic()-7,
                   processes={12:dict(handle=12,pid=12,created=100)},signature=None,warned=False,seenWindow=False)
        obj._launchWatch['exit']=watch
        with patch.dict(namespace, KERNEL32=types.SimpleNamespace(WaitForSingleObject=lambda *args:0,CloseHandle=lambda h:None),
                        USER32=types.SimpleNamespace(GetForegroundWindow=lambda:77),
                        process_snapshot=lambda:[],process_windows=lambda pids:[],
                        json=types.SimpleNamespace(dumps=lambda *args,**kwargs:self.fail('OFF created JSON'))):
            obj._observe_launches()
        self.assertIn('đã thoát',spoken[0])
        self.assertNotIn('nhật ký',spoken[0])
        self.assertIsNone(watch['signature'])
        self.assertFalse(obj._diagnosticEvents)
        self.assertFalse(obj._launchWatch)

    def test_game_exit_after_five_minutes_keeps_code_but_not_private_caption(self):
        obj=self.subject()
        states=[258,0]
        kernel=types.SimpleNamespace(WaitForSingleObject=lambda *args:states.pop(0),
            CloseHandle=lambda h:None,GetExitCodeProcess=lambda h,p:setattr(p._obj,'value',0xc0000005) or True)
        obj._launchWatch['long']=dict(pid=12,name='Game.exe',root=77,started=time.monotonic()-601,
            processes={12:dict(handle=12,pid=12,created=100)},signature=None,warned=False,seenWindow=False)
        with patch.dict(namespace,KERNEL32=kernel,USER32=types.SimpleNamespace(GetForegroundWindow=lambda:88),
                        process_snapshot=lambda:[],observed_process_activity=lambda h:(200,1,512),
                        process_windows=lambda pids:[dict(pid=12,hwnd=88,visible=True,title='PRIVATE')] if pids else []):
            obj._observe_launches()
            self.assertIn('long',obj._launchWatch)
            obj._observe_launches()
        events=list(obj._diagnosticEvents)
        self.assertNotIn('PRIVATE',str(events))
        self.assertTrue(any(e['kind']=='process.activity' for e in events))
        exit_event=[e for e in events if e['kind']=='process.observation'][-1]
        self.assertEqual(json.loads(exit_event['details'])['processes'][0]['exitCode'],0xc0000005)
        self.assertFalse(obj._launchWatch)

    def test_summary_is_disabled_without_touching_sources_and_records_bounded_snapshot(self):
        obj=self.subject()
        class Counter:
            calls=0
            def stats(self):
                self.calls+=1
                return {'max_workers': 3, 'resource_rejections': 2}
        obj._safeQuery=Counter()
        obj._diagnosticEnabled=False
        obj._diagnostic_summary()
        self.assertEqual(list(obj._diagnosticEvents),[])
        self.assertEqual(obj._safeQuery.calls,0)
        obj._diagnosticEnabled=True
        obj._diagnostic_summary()
        events=list(obj._diagnosticEvents)
        self.assertTrue(any(row['kind']=='safequery.summary' and 'resource_rejections' in row['details'] for row in events))
        self.assertTrue(any(row['kind']=='native.hook.summary' for row in events))
        self.assertTrue(any(row['kind']=='resource.nvda' for row in events))
        obj._diagnostic_summary()
        self.assertEqual(list(obj._diagnosticEvents),events)
        self.assertEqual(obj._safeQuery.calls,1)

    def test_disabled_diagnostics_do_not_record_query_or_flush_but_keep_speech_state(self):
        obj=self.subject()
        obj._diagnosticEnabled=False
        obj._trace('command','DO_NOT_RECORD')
        obj._trace_context('DO_NOT_QUERY')
        obj._spoke(['speech continues'])
        obj._flush_diagnostics(True)
        self.assertEqual(list(obj._diagnosticEvents),[])
        self.assertEqual(obj.saved,[])
        self.assertEqual(obj._lastContent,'speech continues')

    def test_policy_change_discards_old_guest_epoch_and_disables_fault_logging(self):
        obj=self.subject()
        obj._trace('old','OLD_EVENT')
        obj._close_fault_log=lambda:None
        obj._enable_fault_log=lambda:None
        with tempfile.TemporaryDirectory() as path:
            obj._config=path
            policy=Path(path)/'winlator-diagnostic-control.txt'
            policy.write_text('off '+'b'*32+'\n')
            obj._refresh_diagnostic_policy()
            self.assertFalse(obj._diagnosticEnabled)
            self.assertEqual(list(obj._diagnosticEvents),[])
            obj._trace('disabled','NO_EVENT')
            obj._flush_diagnostics(True)
            self.assertEqual(obj.saved,[])
            policy.write_text('on '+'c'*32+'\n')
            obj._refresh_diagnostic_policy()
            obj._trace('new','NEW_EVENT')
            obj._flush_diagnostics(True)
            self.assertEqual(obj.saved[-1][1]['epoch'],'c'*32)
            self.assertEqual(obj.saved[-1][1]['events'][0]['details'],'NEW_EVENT')

    def test_ring_evicts_oldest_and_retains_complete_latest_unicode_speech(self):
        obj = self.subject()
        for n in range(100):
            obj._trace('speech', f'old {n} ' + 'ế'*1000)
        obj._trace('speech', 'LATEST😀')
        self.assertLessEqual(obj._diagnosticCharacters, 32000)
        self.assertNotIn('old 0 ', ''.join(e['details'] for e in obj._diagnosticEvents))
        self.assertEqual(obj._diagnosticEvents[-1]['details'], 'LATEST😀')

    def test_long_speech_keeps_more_than_old_repeat_cache_and_masks_password(self):
        obj = self.subject(); text = 'ế'*9000 + 'END'
        obj._spoke([text, object()])
        self.assertEqual(''.join(e['details'] for e in obj._diagnosticEvents), text)
        self.assertEqual(len(obj._lastContent), 2048)
        obj._protected_focus = lambda: True
        obj._spoke(['SECRET_MUST_NOT_LEAK'])
        self.assertNotIn('SECRET_MUST_NOT_LEAK', json.dumps(list(obj._diagnosticEvents)))
        self.assertIn('hidden', obj._diagnosticEvents[-1]['details'])

    def test_flush_is_bounded_atomic_writer_input_with_live_session_and_sequences(self):
        obj = self.subject(); obj._trace('command', 'id=1; action=tab'); obj._flush_diagnostics(True)
        name, frame = obj.saved[-1]
        self.assertEqual(name, 'winlator-diagnostics.json'); self.assertEqual(frame['session'], 'a'*32)
        self.assertEqual(frame['events'][0]['seq'], 1)
        count = len(obj.saved); obj._flush_diagnostics(True); self.assertEqual(count, len(obj.saved))
        self.assertLess(len(json.dumps(frame).encode()), 262144)

    def test_diagnostic_disk_writer_does_not_hold_ring_lock(self):
        obj=self.subject()
        obj._trace('command','id=first')
        entered=threading.Event();release=threading.Event();recorded=threading.Event()
        def slow_write(name,data):
            entered.set()
            release.wait(2)
            obj.saved.append((name,data))
        obj._write=slow_write
        writer=threading.Thread(target=obj._flush_diagnostics,args=(True,))
        writer.start()
        producer=threading.Thread(target=lambda:(obj._trace('reply','id=second'),recorded.set()))
        try:
            self.assertTrue(entered.wait(1))
            producer.start()
            self.assertTrue(recorded.wait(1),'Disk writer blocks key diagnostics')
        finally:
            release.set();writer.join(2)
            if producer.ident is not None:producer.join(2)
        self.assertTrue(obj._diagnosticDirty)
        self.assertEqual(len(obj.saved[0][1]['events']),1)

    def test_diagnostic_write_failure_keeps_pending_journal(self):
        obj=self.subject();obj._trace('command','id=retry')
        obj._write=lambda *args:False
        obj._flush_diagnostics(True)
        self.assertTrue(obj._diagnosticDirty)

    def test_reply_cost_tracks_only_its_own_thread_and_epoch(self):
        obj=self.subject()
        for thread,epoch,expect in [(threading.get_ident(),obj._diagnosticEpoch,True),
                                    (-1,obj._diagnosticEpoch,False),(threading.get_ident(),'old',False)]:
            request=dict(id='sample',action='shortcut',_keyChannel=True,_acceptedAt=time.monotonic()-.15,
                         _costEpoch=epoch,_cpuStart=(thread,time.thread_time()))
            obj._reply(request,True)
            reply=[row['details'] for row in obj._diagnosticEvents if row['kind']=='reply'][-1]
            self.assertEqual('cpuUs=' in reply,expect)
            self.assertEqual('nonCpuUs=' in reply,expect)

    def test_reply_logs_correlation_and_context_without_copying_clipboard_payload(self):
        obj = self.subject(); obj._trace_context = lambda *a, **kw: obj._trace('context', a[0])
        namespace['wx'] = types.SimpleNamespace(CallLater=lambda *args: None)
        obj._erase_reply = lambda identifier: None
        obj._reply(dict(id='request-42', action='copy_last'), True, 'clipboard', 'PRIVATE_CLIPBOARD')
        history = json.dumps(list(obj._diagnosticEvents))
        self.assertIn('request-42', history); self.assertIn('after copy_last', history)
        self.assertNotIn('PRIVATE_CLIPBOARD', history)

    def test_windows_forms_class_families_are_normalized_without_guessing_custom_controls(self):
        family = namespace['control_family']
        self.assertEqual(family('WindowsForms10.BUTTON.app.0.abcd'), 'button')
        self.assertEqual(family('WindowsForms10.EDIT.app.0.abcd'), 'edit')
        self.assertEqual(family('Button'), 'button')
        self.assertEqual(family('UnknownCustomCanvas'), 'unknowncustomcanvas')

    def test_dialog_text_includes_message_body_and_never_edit_values(self):
        snapshot = dict(title='Installer', controls=[dict(family='static', text='Installation failed: missing component.'),
            dict(family='button', text='OK'), dict(family='button', role='group', text='Install options'), dict(family='edit', text='SECRET_MUST_NOT_LEAK')])
        text = namespace['native_window_text'](snapshot)
        self.assertIn('missing component', text); self.assertNotIn('SECRET', text)
        all_text = namespace['native_window_text'](snapshot, True)
        self.assertIn('OK', all_text); self.assertNotIn('SECRET', all_text)
        self.assertIn('Install options. Nhóm', all_text); self.assertNotIn('Install options. Nút', all_text)

    def test_idle_mailbox_and_external_game_route_roundtrip(self):
        obj=self.subject();obj._seen=deque(maxlen=256)
        obj._diagnosticEnabled=False
        namespace['game_list_sample']=lambda identity,**kwargs:self.sample()
        with tempfile.TemporaryDirectory() as path:
            obj._config=path
            filename='winlator-key-command.json'
            self.assertIsNone(obj._read_request(filename))
            request=dict(id='id1',version=1,session=obj._session,created=time.time(),action='shortcut',text='w')
            (Path(path)/filename).write_text(json.dumps(request))
            item=obj._read_request(filename)
            self.assertTrue(item['_keyChannel'])
            self.assertNotIn('_acceptedAt',item)
            self.assertFalse((Path(path)/filename).exists())
            obj._reply(item,True,'external')
            self.assertTrue(obj.saved[-1][1]['observeGame'])
            self.assertEqual(len(obj._diagnosticEvents),0)
            obj._protected_focus=lambda:True
            obj._reply(item,True,'external')
            self.assertNotIn('observeGame',obj.saved[-1][1])

    def test_foreign_key_route_does_not_call_the_blocked_nvda_gui(self):
        obj = self.subject()
        class Stop:
            stopped = False
            def is_set(self): return self.stopped
            def wait(self, seconds): self.stopped = True
        class User32:
            def GetForegroundWindow(self): return 55
            def GetClassNameW(self, hwnd, buffer, size): buffer.value = 'WindowsForms10.Window.app.fixture'
            def GetWindowThreadProcessId(self, hwnd, pid): pid._obj.value = os.getpid()+1; return 7
        namespace['USER32'] = User32()
        obj._keyStop = Stop(); obj._trace_context = lambda *a, **kw: None
        obj._read_request = lambda name: dict(id='key-42', action='shortcut', text='enter', created=time.time())
        obj._key_loop()
        reply = next(value for name, value in obj.saved if name=='winlator-key-reply.json')
        self.assertTrue(reply['ok']); self.assertEqual(reply['effect'], 'external')
        self.assertEqual(reply['id'], 'key-42')

    def test_expired_native_key_never_executes_after_the_gui_unblocks(self):
        obj = self.subject(); obj._trace_context = lambda *a, **kw: None
        executed = []; obj._execute = executed.append
        obj._execute_key_on_gui(dict(id='expired-1', action='shortcut', text='enter', created=time.time()-8, _keyChannel=True))
        self.assertEqual(executed, [])
        reply = next(value for name,value in obj.saved if name=='winlator-key-reply.json')
        self.assertFalse(reply['ok']); self.assertEqual(reply['effect'], 'expired')

    def test_window_transition_reroutes_a_waiting_key_without_executing_it_twice(self):
        obj=self.subject();obj._trace_context=lambda *a,**kw: None
        request=dict(id='transition-1', action='shortcut', text='enter', created=time.time(), _keyChannel=True, _guiState='queued')
        obj._pendingGuiKey=request;obj._foreign_foreground=lambda: True
        executed=[];obj._execute=executed.append
        obj._check_pending_key();obj._execute_key_on_gui(request)
        self.assertEqual(executed,[])
        replies=[value for name,value in obj.saved if name=='winlator-key-reply.json']
        self.assertEqual(len(replies),1);self.assertEqual(replies[0]['effect'],'external')

    def test_late_old_key_acknowledgement_cannot_overwrite_a_newer_key(self):
        obj=self.subject();obj._trace_context=lambda *a,**kw: None;obj._latestKeyId='new-request'
        obj._reply(dict(id='old-request',action='shortcut',_keyChannel=True),True,'external')
        self.assertFalse(any(name=='winlator-key-reply.json' for name,value in obj.saved))

    def test_cancelled_native_key_does_not_execute_even_if_the_gui_recovers_quickly(self):
        obj=self.subject();obj._trace_context=lambda *a,**kw: None;obj._key_cancelled=lambda request: True
        request=dict(id='cancelled-1', action='shortcut', text='enter', created=time.time(), _keyChannel=True, _guiState='queued')
        executed=[];obj._execute=executed.append
        obj._execute_key_on_gui(request)
        self.assertEqual(executed,[])
        reply=next(value for name,value in obj.saved if name=='winlator-key-reply.json')
        self.assertFalse(reply['ok']);self.assertEqual(reply['effect'],'cancelled')

    def test_foreign_control_focus_always_detaches_even_when_set_focus_raises(self):
        class User32:
            attached=[]
            def GetForegroundWindow(self):return 77
            def GetAncestor(self,target,mode):return 77
            def IsWindowEnabled(self,target):return True
            def IsWindowVisible(self,target):return True
            def GetAsyncKeyState(self,key):return 0
            def GetWindowThreadProcessId(self,target,pid):return 9
            def AttachThreadInput(self,current,target,attach):self.attached.append(attach);return True
            def SetFocus(self,target):raise RuntimeError('fixture focus failure')
        user=User32();namespace['USER32']=user
        old=namespace['ctypes'];namespace['ctypes']=types.SimpleNamespace(windll=types.SimpleNamespace(kernel32=types.SimpleNamespace(GetCurrentThreadId=lambda:3)))
        try:
            with self.assertRaises(RuntimeError):namespace['focus_native_control'](88,77)
            self.assertEqual(user.attached,[True,False])
        finally:namespace['ctypes']=old

    def test_native_role_survives_nvdas_later_unknown_generic_client_overlay(self):
        obj=self.subject()
        namespace['controlTypes']=types.SimpleNamespace(Role=types.SimpleNamespace(UNKNOWN=0,BUTTON=9))
        marker=type('NativeOverlay',(),{});generic=type('ContentGenericClient',(),{'role':0})
        namespace['WinlatorNativeControl']=marker;namespace['native_role']=lambda hwnd:'BUTTON'
        classes=[generic]
        obj.chooseNVDAObjectOverlayClasses(types.SimpleNamespace(role=9,IAccessibleChildID=0,windowHandle=42),classes)
        self.assertIs(classes[0],marker)
        self.assertTrue(any(e['kind']=='role.repair' and 'hwnd=42' in e['details'] for e in obj._diagnosticEvents))

    def test_encoding_repair_is_reversible_and_keeps_vietnamese_and_input_intact(self):
        recover=namespace['recover_legacy_text']
        self.assertEqual(recover('ÐÅÏ¢£º'), '信息：')
        self.assertEqual(recover('ÓïÒô¿âÅäÖÃ vùng đang có focus'), '语音库配置 vùng đang có focus')
        for text in ['Tiếng Việt, cài đặt', 'café déjà vu', 'plain ASCII 123', 'ÐÓÎÏ not a known phrase']:
            self.assertEqual(recover(text),text)

    def test_technical_dialog_summary_retains_the_failure_and_full_log_remains_available(self):
        raw='The method or operation is not implemented.\n at System.Runtime.InteropServices.RegistrationServices.RegisterAssembly (...)'
        brief=namespace['dialog_brief'](raw)
        self.assertIn('Không hoàn tất',brief);self.assertIn('.NET',brief)
        self.assertNotIn('Install finished',brief);self.assertNotIn('RegisterAssembly',brief)
        self.assertIn('RegisterAssembly',raw)
        result=namespace['dialog_brief']('Install finished. Right click any executable.',True)
        self.assertIn('Chưa thể xác nhận',result)
        self.assertNotEqual(result,namespace['dialog_brief']('Install finished. Right click any executable.',False))

    def test_async_file_operation_reports_pending_before_completion_and_never_replays(self):
        obj=self.subject();obj._trace_context=lambda *a,**kw:None
        tasks=[];namespace['wx']=types.SimpleNamespace(CallLater=lambda *args:tasks.append(args))
        namespace['ui']=types.SimpleNamespace(message=lambda text:None)
        clock=types.SimpleNamespace(now=100.0)
        old_time=namespace['time'];old_ctypes=namespace['ctypes']
        class User32:
            posts=[]
            text='WFM-NVDA-3'
            def GetDlgItem(self,root,cid):return cid
            def GetWindowTextW(self,hwnd,buffer,size):buffer.value=self.text
            def PostMessageW(self,*args):self.posts.append(args);return True
            def GetForegroundWindow(self):return 77
        user=User32();namespace['USER32']=user
        namespace['ctypes']=types.SimpleNamespace(create_unicode_buffer=ctypes.create_unicode_buffer,windll=types.SimpleNamespace(kernel32=types.SimpleNamespace(GetTickCount=lambda:1000)))
        namespace['time']=types.SimpleNamespace(monotonic=lambda:clock.now,time=time.time)
        namespace['secrets']=types.SimpleNamespace(randbelow=lambda n:41)
        namespace['WFM_ACTIONS']={'enter':7}
        try:
            obj._wfm_start(dict(id='slow-enter',action='enter'),77,'enter')
            reply=next(value for name,value in obj.saved if name=='winlator-reply.json')
            self.assertEqual(reply['effect'],'pending');self.assertEqual(len(user.posts),1)
            pending=obj._wfmPending;clock.now=105.1;user.text='42|done|1'
            obj._collect_launches=lambda root:None
            namespace['native_focus_text']=lambda:'Real selected item'
            namespace['speech']=types.SimpleNamespace(cancelSpeech=lambda:None)
            obj._wfm_poll(pending)
            self.assertIsNone(obj._wfmPending);self.assertEqual(len(user.posts),1)
            self.assertTrue(any(e['kind']=='operation.completed' and '5100' in e['details'] for e in obj._diagnosticEvents))
        finally:
            namespace['time']=old_time;namespace['ctypes']=old_ctypes

    def test_native_close_sends_one_system_close_and_does_not_close_the_next_window(self):
        obj=self.subject();obj._trace_context=lambda *a,**kw:None
        tasks=[];namespace['wx']=types.SimpleNamespace(CallLater=lambda *args:tasks.append(args))
        spoken=[];obj._control_message=spoken.append
        class User32:
            posts=[]
            def GetForegroundWindow(self):return 77
            def GetWindowThreadProcessId(self,hwnd,pid):pid._obj.value=os.getpid()+1
            def IsWindowEnabled(self,hwnd):return True
            def PostMessageW(self,*args):self.posts.append(args);return True
            def IsWindow(self,hwnd):return False
        user=User32();namespace['USER32']=user
        obj._close_window(dict(id='close-1',action='close_window'))
        self.assertEqual(user.posts,[(77,0x112,0xf060,0)])
        obj._close_poll('close-1',77,os.getpid()+1,0)
        self.assertEqual(len(user.posts),1);self.assertIn('Đã đóng cửa sổ.',spoken)

    def test_close_quiesces_only_target_hooks_before_posting_and_resumes_after_cancel(self):
        obj=self.subject()
        calls=[]
        class User32:
            fg=77
            def GetForegroundWindow(self):return self.fg
            def GetWindowThreadProcessId(self,hwnd,pid):pid._obj.value=444
            def IsWindowEnabled(self,hwnd):return True
            def IsWindow(self,hwnd):return hwnd==77
            def PostMessageW(self,*args):calls.append(('post',args));return True
        user=User32()
        obj._nativeHookReceiver=types.SimpleNamespace(
            suspend_target=lambda pid:calls.append(('suspend',pid)) or True,
            resume_target=lambda pid:calls.append(('resume',pid)))
        tasks=[]
        with patch.dict(namespace, USER32=user, wx=types.SimpleNamespace(CallLater=lambda *args:tasks.append(args))):
            obj._close_window(dict(id='modal',action='close_window'))
            self.assertEqual(calls,[('suspend',444),('post',(77,0x112,0xf060,0))])
            self.assertEqual(obj._closeHookPause,('modal',444))
            obj._finish_close_hook_pause('stale')
            self.assertEqual(len(calls),2)
            for attempt in range(5):
                obj._close_confirmation_poll('modal',77,444,88,attempt)
            self.assertEqual(calls[-1],('resume',444))
            self.assertIsNone(obj._closeHookPause)

    def test_close_never_posts_when_hook_detach_is_unconfirmed_or_focus_changes(self):
        obj=self.subject()
        calls=[]
        class User32:
            fg=77
            def GetForegroundWindow(self):return self.fg
            def GetWindowThreadProcessId(self,hwnd,pid):pid._obj.value=444
            def IsWindowEnabled(self,hwnd):return True
            def PostMessageW(self,*args):raise AssertionError('must not close')
        user=User32()
        obj._control_message=lambda *args:None
        obj._nativeHookReceiver=types.SimpleNamespace(
            suspend_target=lambda pid:False,
            resume_target=lambda pid:calls.append(pid))
        with patch.dict(namespace, USER32=user):
            obj._close_window(dict(id='timeout',action='close_window'))
            self.assertEqual(obj.saved[-1][1]['effect'],'hook-pause-timeout')
            def change_focus(pid):
                user.fg=78
                return True
            obj._nativeHookReceiver.suspend_target=change_focus
            obj._close_window(dict(id='moved',action='close_window'))
            self.assertEqual(obj.saved[-1][1]['effect'],'window-changed')
            self.assertEqual(calls,[444])

    def test_close_hook_table_requires_both_architectures_and_rejects_stale_acks(self):
        from native_hook_receiver import NativeHookReceiver, PAUSE_SLOT, PAUSE_SLOTS
        receiver=NativeHookReceiver.__new__(NativeHookReceiver)
        receiver._pause_map=bytearray(PAUSE_SLOT.size*PAUSE_SLOTS)
        receiver._pause_lock=threading.Lock()
        receiver._pause_slots={}
        receiver._pause_generation=0
        receiver._closed=threading.Event()
        receiver._lock=threading.Lock()
        receiver._events=deque(maxlen=64)
        def x86_ack():
            pid,generation,_,x64=PAUSE_SLOT.unpack_from(receiver._pause_map,0)
            PAUSE_SLOT.pack_into(receiver._pause_map,0,pid,generation,generation,x64)
            return None
        def x64_ack():
            pid,generation,x86,_=PAUSE_SLOT.unpack_from(receiver._pause_map,0)
            PAUSE_SLOT.pack_into(receiver._pause_map,0,pid,generation,x86,generation)
            return None
        receiver._architectures={'x86':types.SimpleNamespace(poll=x86_ack),
                                 'x64':types.SimpleNamespace(poll=lambda:None)}
        self.assertFalse(receiver.suspend_target(444,timeout=.02))
        self.assertEqual(PAUSE_SLOT.unpack_from(receiver._pause_map,0)[0],0)
        receiver._architectures['x64'].poll=x64_ack
        self.assertTrue(receiver.suspend_target(555,timeout=.1))
        self.assertEqual(PAUSE_SLOT.unpack_from(receiver._pause_map,0),(555,2,2,2))
        receiver.resume_target(555)
        self.assertEqual(PAUSE_SLOT.unpack_from(receiver._pause_map,0)[0],0)

    def test_close_shortcut_refuses_to_close_a_different_window_after_queue_delay(self):
        obj=self.subject();obj._trace_context=lambda *a,**kw:None
        class User32:
            def GetForegroundWindow(self):return 78
            def GetWindowThreadProcessId(self,hwnd,pid):pid._obj.value=555
            def PostMessageW(self,*args):raise AssertionError('Must not send close to a replacement window')
        namespace['USER32']=User32()
        obj._close_window(dict(id='old-window',action='close_window',_closeTarget=(77,444)))
        self.assertEqual(next(value for name,value in obj.saved if name=='winlator-reply.json')['effect'],'window-changed')

    def test_utf8_misdecoded_as_mixed_windows_1252_is_repaired_without_damaging_valid_text(self):
        recover=namespace['recover_legacy_text']
        original='若游戏无法运行或者想替换游戏默认语音，请复制文件。'
        def broken(raw):
            return ''.join(bytes([b]).decode('cp1252') if b not in (129,141,143,144,157) else chr(b) for b in raw)
        self.assertEqual(recover(broken(original.encode())),original)
        mixed='随便进入配置然后退出。'
        self.assertEqual(recover(broken(mixed.encode())+'. Ô nhập liệu.'),mixed+'. Ô nhập liệu.')
        self.assertEqual(recover(broken('Tiếng Việt đang hoạt động'.encode())),'Tiếng Việt đang hoạt động')
        for valid in ['Tiếng Việt, cài đặt','café déjà vu','Thông tin 文件','NVDA Windows 11']:
            self.assertEqual(recover(valid),valid)

    def test_editor_fallback_queries_only_the_caret_line_and_keeps_character_navigation(self):
        old_message=namespace.get('_message')
        old_user32=namespace['USER32']
        calls=[]
        def message(hwnd,msg,wparam=0,lparam=0):
            calls.append(msg)
            if msg==0xd2:return 0
            if msg==0xc9:return 1
            if msg==0xbb:return 10
            if msg==0xc1:return 6
            if msg==0xe:return len('FIRST123\r\nSECOND\r\nTHIRD')
            if msg==0xd:
                self.assertEqual(wparam,len('FIRST123\r\nSECOND\r\nTHIRD')+1)
                raw='FIRST123\r\nSECOND\r\nTHIRD'.encode('utf-16-le')[:(wparam-1)*2]
                ctypes.memmove(lparam,raw+b'\0\0',len(raw)+2)
                return len(raw)//2
            if msg==0xb0:
                self.assertEqual((wparam,lparam),(0,0))
                return 11 | (11<<16)
            raise AssertionError('Unexpected control query: '+hex(msg))
        namespace['_message']=message
        namespace['USER32']=types.SimpleNamespace(GetWindowLongW=lambda *args:0)
        try:
            self.assertEqual(namespace['native_edit_text'](88,'down'),'SECOND')
            self.assertEqual(namespace['native_edit_text'](88,'right'),'E')
            self.assertNotIn(0xc4,calls)
            self.assertEqual(calls.count(0xd),2)
        finally:
            namespace['_message']=old_message
            namespace['USER32']=old_user32

    def test_external_feedback_does_not_interrupt_natural_line_speech_for_the_same_focus(self):
        obj=self.subject();obj._trace_context=lambda *a,**kw:None
        obj._remember_external_key(dict(id='line-down',text='down'))
        obj._spoke(['FIRST LINE'])
        namespace['native_window_snapshot']=lambda:dict(hwnd=77,dialog=False)
        namespace['control_action']=lambda action:False
        namespace['native_focus_text']=lambda *args:(_ for _ in ()).throw(AssertionError('Natural speech must not trigger a second document read'))
        obj._external_feedback('line-down',0)
        self.assertEqual(obj._diagnosticEvents[-1]['kind'],'feedback.suppressed')

    def test_external_feedback_still_reads_when_natural_speech_belongs_to_another_focus(self):
        obj=self.subject();obj._trace_context=lambda *a,**kw:None
        obj._remember_external_key(dict(id='new-focus',text='down'))
        obj._spoke(['OTHER LINE']);obj._naturalSpeechFocus=(77,123,99)
        namespace['native_window_snapshot']=lambda:dict(hwnd=77,dialog=False)
        namespace['control_action']=lambda action:False
        namespace['native_focus_text']=lambda action:'SECOND LINE'
        namespace['api']=types.SimpleNamespace(getFocusObject=lambda:None)
        spoken=[];namespace['ui']=types.SimpleNamespace(message=spoken.append)
        namespace['speech']=types.SimpleNamespace(cancelSpeech=lambda:None)
        obj._external_feedback('new-focus',0)
        self.assertEqual(spoken,['SECOND LINE'])

    def test_detailed_error_retains_query_codes_and_locations_but_not_private_arguments(self):
        obj=self.subject()
        try:
            error=OSError(1460,'PRIVATE_TYPED_SECRET')
            error.controlQuery=dict(hwnd=88,message='0xc4',timeoutMs=150)
            raise error
        except OSError as error:obj._trace_error('operation.feedback.error',error,id='request-7')
        report=json.loads(obj._diagnosticEvents[-1]['details'])
        self.assertEqual(report['errno'],1460);self.assertEqual(report['controlQuery']['hwnd'],88)
        self.assertTrue(report['frames']);self.assertEqual(report['id'],'request-7')
        self.assertNotIn('PRIVATE_TYPED_SECRET',json.dumps(report))

    def test_game_observation_follows_a_live_child_after_the_launcher_exits_and_releases_only_handles(self):
        obj=self.subject();closed=[]
        states={11:0,22:258}
        class Kernel:
            def WaitForSingleObject(self,handle,timeout):return states[handle]
            def GetExitCodeProcess(self,handle,code):code._obj.value=259;return True
            def CloseHandle(self,handle):closed.append(handle)
        namespace['KERNEL32']=Kernel()
        namespace['USER32']=types.SimpleNamespace(GetForegroundWindow=lambda:77)
        namespace['process_snapshot']=lambda:[dict(pid=22,parent=11,name='Child.exe')]
        namespace['open_observed_process']=lambda pid:dict(handle=pid,pid=pid,created=200)
        namespace['observed_process_end']=lambda handle:300
        namespace['process_windows']=lambda pids:[dict(pid=22,hwnd=88,visible=True,title='Game child')] if 22 in pids else []
        watch=dict(pid=11,name='Launcher.exe',root=77,started=time.monotonic()-7,
                   processes={11:dict(handle=11,pid=11,created=100)},signature=None,warned=False,seenWindow=False)
        obj._launchWatch['launch-1']=watch
        obj._control_message=lambda text: self.fail('A visible descendant must not produce a no-window warning')
        obj._observe_launches()
        self.assertIn('launch-1',obj._launchWatch);self.assertTrue(watch['seenWindow'])
        observation=json.loads(next(e['details'] for e in obj._diagnosticEvents if e['kind']=='process.observation'))
        self.assertEqual(observation['processes'][0],dict(pid=11,state='exited',exitCode=259))
        self.assertEqual(observation['windows'][0]['pid'],22)
        states[22]=0;obj._observe_launches()
        self.assertFalse(obj._launchWatch);self.assertEqual(closed,[11,22])

    def test_running_game_without_a_visible_window_warns_once_and_continues_observation(self):
        obj=self.subject();spoken=[];obj._control_message=spoken.append
        namespace['KERNEL32']=types.SimpleNamespace(WaitForSingleObject=lambda *args:258)
        namespace['USER32']=types.SimpleNamespace(GetForegroundWindow=lambda:77)
        namespace['process_snapshot']=lambda:[];namespace['process_windows']=lambda pids:[]
        obj._launchWatch['hidden']=dict(pid=11,name='Game.exe',root=77,started=time.monotonic()-7,
                                      processes={11:dict(handle=11,pid=11,created=100)},signature=None,warned=False,seenWindow=False)
        obj._observe_launches();obj._observe_launches()
        self.assertEqual(len(spoken),1);self.assertIn('đang chạy',spoken[0]);self.assertNotIn('nhật ký',spoken[0]);self.assertIn('hidden',obj._launchWatch)

    def test_exited_game_without_a_visible_window_reports_exit(self):
        obj=self.subject();spoken=[];closed=[];obj._control_message=spoken.append
        namespace['KERNEL32']=types.SimpleNamespace(WaitForSingleObject=lambda *args:0,GetExitCodeProcess=lambda h,p:False,CloseHandle=closed.append)
        namespace['USER32']=types.SimpleNamespace(GetForegroundWindow=lambda:77)
        namespace['process_snapshot']=lambda:[];namespace['process_windows']=lambda pids:[]
        obj._launchWatch['exited']=dict(pid=12,name='Game.exe',root=77,started=time.monotonic()-7,
                                       processes={12:dict(handle=12,pid=12,created=100)},signature=None,warned=False,seenWindow=False)
        obj._observe_launches()
        self.assertEqual(len(spoken),1);self.assertIn('đã thoát',spoken[0]);self.assertNotIn('exited',obj._launchWatch)

    def test_active_game_loading_announces_progress_milestones(self):
        obj=self.subject();spoken=[];obj._control_message=spoken.append
        old_act=namespace['observed_process_activity']
        self.addCleanup(lambda:namespace.__setitem__('observed_process_activity',old_act))
        activity=[100]
        namespace['observed_process_activity']=lambda handle:(activity[0],0,0)
        namespace['KERNEL32']=types.SimpleNamespace(WaitForSingleObject=lambda *args:258,CloseHandle=lambda h:None)
        namespace['USER32']=types.SimpleNamespace(GetForegroundWindow=lambda:77)
        namespace['process_snapshot']=lambda:[];namespace['process_windows']=lambda pids:[]
        now=time.monotonic()
        obj._launchWatch['prog']=dict(pid=21,name='Game.exe',root=77,started=now-6,
                                      processes={21:dict(handle=21,pid=21,created=100)},signature=None,warned=False,seenWindow=False)
        obj._observe_launches()
        self.assertEqual(len(spoken),1);self.assertIn('8%',spoken[0])
        activity[0]=500
        obj._launchWatch['prog']['started']=now-20
        obj._launchWatch['prog']['lastAnnouncedAt']=now-15
        obj._observe_launches()
        self.assertEqual(len(spoken),2);self.assertIn('20%',spoken[1])
        activity[0]=1200
        obj._launchWatch['prog']['started']=now-65
        obj._launchWatch['prog']['lastAnnouncedAt']=now-15
        obj._observe_launches()
        self.assertEqual(len(spoken),3);self.assertIn('50%',spoken[2])

    def test_stalled_game_announces_freeze_warning_instead_of_faking_progress(self):
        obj=self.subject();spoken=[];obj._control_message=spoken.append
        old_act=namespace['observed_process_activity']
        self.addCleanup(lambda:namespace.__setitem__('observed_process_activity',old_act))
        namespace['observed_process_activity']=lambda handle:(250,10,4096)
        namespace['KERNEL32']=types.SimpleNamespace(WaitForSingleObject=lambda *args:258,CloseHandle=lambda h:None)
        namespace['USER32']=types.SimpleNamespace(GetForegroundWindow=lambda:77)
        namespace['process_snapshot']=lambda:[];namespace['process_windows']=lambda pids:[]
        now=time.monotonic()
        obj._launchWatch['stall']=dict(pid=22,name='Game.exe',root=77,started=now-25,
                                       processes={22:dict(handle=22,pid=22,created=100)},signature=None,warned=True,seenWindow=False,
                                       lastActivity=(250,10,4096),lastActiveAt=now-22,lastPercent=8,lastAnnouncedAt=now-18,stallWarned=False)
        obj._observe_launches()
        self.assertEqual(len(spoken),1);self.assertIn('treo',spoken[0]);self.assertEqual(obj._launchWatch['stall']['lastPercent'],8)
        obj._observe_launches()
        self.assertEqual(len(spoken),1)

    def test_foreground_busy_window_announces_progress_and_clears_when_responsive(self):
        obj=self.subject();spoken=[];closed=[];obj._control_message=spoken.append
        old_act=namespace['observed_process_activity'];old_resp=namespace['window_is_responsive']
        old_cls=namespace['window_class'];old_open=namespace.get('open_observed_process')
        self.addCleanup(lambda:(namespace.__setitem__('observed_process_activity',old_act),
                                namespace.__setitem__('window_is_responsive',old_resp),
                                namespace.__setitem__('window_class',old_cls),
                                namespace.__setitem__('open_observed_process',old_open) if old_open is not None else namespace.pop('open_observed_process',None)))
        responsive=[False];activity=[100]
        namespace['observed_process_activity']=lambda handle:(activity[0],1,100)
        namespace['window_is_responsive']=lambda hwnd,timeout=150:responsive[0]
        namespace['window_class']=lambda hwnd:'pygame'
        namespace['open_observed_process']=lambda pid:dict(handle=99,created=1,pid=pid)
        namespace['KERNEL32']=types.SimpleNamespace(CloseHandle=closed.append)
        def fake_pid(hwnd,ptr):
            ptr._obj.value=216
            return 1
        def fake_text(hwnd,buf,size):
            buf.value='Puerto Bravo'
            return len(buf.value)
        namespace['USER32']=types.SimpleNamespace(GetForegroundWindow=lambda:65692,GetWindowThreadProcessId=fake_pid,GetWindowTextW=fake_text)
        obj._observe_foreground_busy()
        self.assertIsNotNone(obj._busyWatch);self.assertEqual(spoken,[])
        now=time.monotonic()
        activity[0]=400
        obj._busyWatch['started']=now-10
        obj._observe_foreground_busy()
        self.assertEqual(len(spoken),1);self.assertIn('8%',spoken[0])
        responsive[0]=True
        obj._observe_foreground_busy()
        self.assertIsNone(obj._busyWatch);self.assertEqual(closed,[99])

    def test_ci_guard_blocks_bridge_injection_but_allows_nvdas_own_caret_replay(self):
        guard=ast.parse(Path(__file__).with_name('test_no_injection_plugin.py').read_text())
        check=next(node for node in ast.walk(guard) if isinstance(node,ast.FunctionDef) and node.name=='check')
        with tempfile.TemporaryDirectory() as folder:
            Path(folder,'winlator-test-block-injection').write_text('CI only')
            scope=dict(__name__='guard',self=types.SimpleNamespace(_config=folder),sys=sys,os=os)
            exec(compile(ast.Module(body=[check],type_ignores=[]),'<guard>','exec'),scope)
            exec('check()',dict(__name__='editableText',check=scope['check']))
            self.assertFalse(Path(folder,'winlator-test-injection-attempts').exists())
            with self.assertRaises(RuntimeError):
                exec('check()',dict(__name__='globalPlugins.winlatorStartup',check=scope['check']))
            self.assertEqual(Path(folder,'winlator-test-injection-attempts').read_text(),'1\n')

    def test_control_family_normalizes_richedit_and_easylanguage_label(self):
        cf = namespace['control_family']
        self.assertEqual(cf('RichEdit20A'), 'edit')
        self.assertEqual(cf('RichEdit20W'), 'edit')
        self.assertEqual(cf('RICHEDIT50W'), 'edit')
        self.assertEqual(cf('_EL_Label'), 'static')
        self.assertEqual(cf('WindowsForms10.EDIT.app.0.141b42a'), 'edit')
        self.assertEqual(cf('ListBox'), 'listbox')


    def test_tab_fallback_focuses_richedit_when_raw_window_keeps_focus_on_root(self):
        obj = self.subject(); obj._trace_context = lambda *a, **kw: None
        obj._externalKeys.append(dict(id='tab-1', started=time.monotonic()-1, shortcut='tab', focus=(66014, 468, 66014)))
        focused_targets = []
        old_nfi = namespace['native_focus_identity']
        old_inv = namespace.get('native_inventory')
        old_fnc = namespace.get('focus_native_control')
        old_sa = namespace['shortcut_action']
        try:
            namespace['shortcut_action'] = lambda text: 'shift_tab' if text == 'shift+tab' else text
            namespace['native_focus_identity'] = lambda: (66014, 468, 66014)
            namespace['native_window_snapshot'] = lambda: dict(hwnd=66014, dialog=False, controls=[])
            namespace['control_action'] = lambda action: False
            namespace['native_inventory'] = lambda root: dict(hwnd=root, controls=[
                dict(hwnd=66028, kind='_EL_Label', role='STATICTEXT', text=',欢迎您的到来', visible=True, enabled=True, tabstop=False),
                dict(hwnd=66040, kind='RichEdit20A', role='EDITABLETEXT', text='', visible=True, enabled=True, tabstop=True),
                dict(hwnd=66030, kind='Button', role='BUTTON', text='按钮', visible=True, enabled=True, tabstop=True),
            ])
            namespace['focus_native_control'] = lambda target, root, report=None: (focused_targets.append((target, root)) or True)
            namespace['native_focus_text'] = lambda action=None: 'Trống. Ô nhập liệu.'
            namespace['api'] = types.SimpleNamespace(getFocusObject=lambda: None)
            spoken = []; namespace['ui'] = types.SimpleNamespace(message=spoken.append)
            namespace['speech'] = types.SimpleNamespace(cancelSpeech=lambda: None)
            obj._external_feedback('tab-1', 0)
            self.assertEqual(focused_targets, [(66040, 66014)])
            self.assertEqual(spoken, ['Trống. Ô nhập liệu.'])
            self.assertTrue(any(e['kind'] == 'accessibility.tab_fallback' and 'target=66040' in e['details'] for e in obj._diagnosticEvents))
        finally:
            namespace['native_focus_identity'] = old_nfi
            namespace['native_inventory'] = old_inv
            namespace['focus_native_control'] = old_fnc
            namespace['shortcut_action'] = old_sa

    def test_tab_fallback_cycles_from_edit_to_button_when_app_ignores_tab(self):
        obj = self.subject(); obj._trace_context = lambda *a, **kw: None
        obj._externalKeys.append(dict(id='tab-2', started=time.monotonic()-1, shortcut='tab', focus=(66014, 468, 66040)))
        focused_targets = []
        old_nfi = namespace['native_focus_identity']
        old_inv = namespace.get('native_inventory')
        old_fnc = namespace.get('focus_native_control')
        old_sa = namespace['shortcut_action']
        old_u32 = namespace.get('USER32')
        try:
            namespace['shortcut_action'] = lambda text: 'shift_tab' if text == 'shift+tab' else text
            namespace['USER32'] = types.SimpleNamespace(GetWindowLongW=lambda hwnd, idx: 0x10000)
            namespace['native_focus_identity'] = lambda: (66014, 468, 66040)
            namespace['native_window_snapshot'] = lambda: dict(hwnd=66014, dialog=False, controls=[])
            namespace['control_action'] = lambda action: False
            namespace['native_inventory'] = lambda root: dict(hwnd=root, controls=[
                dict(hwnd=66040, kind='RichEdit20A', role='EDITABLETEXT', text='', visible=True, enabled=True, tabstop=True),
                dict(hwnd=66030, kind='Button', role='BUTTON', text='按钮', visible=True, enabled=True, tabstop=True),
            ])
            namespace['focus_native_control'] = lambda target, root, report=None: (focused_targets.append((target, root)) or True)
            namespace['native_focus_text'] = lambda action=None: '按钮. Nút.'
            namespace['api'] = types.SimpleNamespace(getFocusObject=lambda: None)
            spoken = []; namespace['ui'] = types.SimpleNamespace(message=spoken.append)
            namespace['speech'] = types.SimpleNamespace(cancelSpeech=lambda: None)
            obj._external_feedback('tab-2', 0)
            self.assertEqual(focused_targets, [(66030, 66014)])
            self.assertEqual(spoken, ['按钮. Nút.'])
        finally:
            namespace['native_focus_identity'] = old_nfi
            namespace['native_inventory'] = old_inv
            namespace['focus_native_control'] = old_fnc
            namespace['shortcut_action'] = old_sa
            namespace['USER32'] = old_u32


    def test_active_editable_prompt_detects_focused_edit_ignores_readonly_and_detects_sole_root_richedit(self):
        old_nfi = namespace['native_focus_identity']
        old_u32 = namespace.get('USER32')
        old_inv = namespace.get('native_inventory')
        try:
            class U32:
                def __init__(self, styles, classes):
                    self.styles = styles; self.classes = classes
                def IsWindowVisible(self, h): return True
                def IsWindowEnabled(self, h): return True
                def GetClassNameW(self, h, buf, n): buf.value = self.classes.get(h, '')
                def GetWindowLongW(self, h, idx): return self.styles.get(h, 0)

            namespace['native_focus_identity'] = lambda: (66014, 468, 66040)
            namespace['USER32'] = U32({66040: 0x10000}, {66040: 'RichEdit20A'})
            self.assertEqual(namespace['active_editable_prompt'](), dict(hwnd=66040, root=66014, pid=468, password=False))

            namespace['USER32'] = U32({66040: 0x10020}, {66040: 'Edit'})
            self.assertEqual(namespace['active_editable_prompt'](), dict(hwnd=66040, root=66014, pid=468, password=True))

            namespace['USER32'] = U32({66040: 0x10800}, {66040: 'Edit'})
            self.assertIsNone(namespace['active_editable_prompt']())

            namespace['native_focus_identity'] = lambda: (66014, 468, 66014)
            namespace['USER32'] = U32({66040: 0x10000}, {66040: 'RichEdit20A'})
            namespace['native_inventory'] = lambda root: dict(hwnd=root, controls=[
                dict(hwnd=66028, kind='_EL_Label', role='STATICTEXT', text='hi', visible=True, enabled=True, tabstop=False),
                dict(hwnd=66040, kind='RichEdit20A', role='EDITABLETEXT', text='', visible=True, enabled=True, tabstop=True),
            ])
            self.assertEqual(namespace['active_editable_prompt'](), dict(hwnd=66040, root=66014, pid=468, password=False))
        finally:
            namespace['native_focus_identity'] = old_nfi
            namespace['USER32'] = old_u32
            namespace['native_inventory'] = old_inv


    def test_targeted_edit_rejects_changed_field_and_verifies_focus_before_typing(self):
        expected = dict(root=77, hwnd=88, pid=123, password=False)
        state = [77,123,77]
        sent = []
        changes = {
            'native_focus_identity': lambda: tuple(state),
            'active_editable_prompt': lambda: expected,
            'focus_native_control': lambda hwnd, root, report: (state.__setitem__(2,hwnd) or True),
            'send_text': sent.append,
            '_message': lambda hwnd, msg, start, end: sent.append((hwnd,msg,start,end)),
            'keyboardHandler': types.SimpleNamespace(KeyboardInputGesture=types.SimpleNamespace(
                fromName=lambda name: types.SimpleNamespace(send=lambda: sent.append(name)))),
        }
        old = {key:namespace.get(key) for key in changes}
        namespace.update(changes)
        try:
            send = namespace['send_targeted_edit']
            self.assertEqual(send('77:99:123:0:1:private'), (False,'edit-target-changed'))
            self.assertEqual(send('77:88:456:0:1:private'), (False,'edit-target-changed'))
            self.assertEqual(send('77:88:123:1:1:private'), (False,'edit-target-changed'))
            self.assertEqual(sent, [])
            self.assertEqual(send('77:88:123:0:1:Tiếng Việt:123'), (True,'edit-input-dispatched'))
            self.assertEqual(sent, ['Tiếng Việt:123','enter'])
            state[2]=77
            namespace['focus_native_control']=lambda *args:False
            self.assertEqual(send('77:88:123:0:1:another'), (False,'edit-focus-unavailable'))
            self.assertEqual(len(sent),2)
            state[2]=88
            self.assertEqual(send('77:88:123:0:2:42'), (True,'edit-input-dispatched'))
            self.assertEqual(sent[2:], [(88,0xb1,0,-1),'42','enter'])
            self.assertEqual(send('77:88:123:0:2:-1'), (False,'invalid-edit-target'))
            self.assertEqual(send('77:88:123:0:2:2147483648'), (False,'invalid-edit-target'))
            self.assertEqual(send('77:88:123:1:2:42'), (False,'invalid-edit-target'))
            self.assertEqual(len(sent),5)
        finally:
            namespace.update(old)

    def test_old_natural_speech_cannot_silence_the_next_key_and_duplicate_is_ignored(self):
        obj=self.subject();obj._trace_context=lambda *a,**kw:None
        obj._remember_external_key(dict(id='first',text='down'))
        obj._spoke(['FIRST LINE'])
        obj._remember_external_key(dict(id='second',text='down'))
        namespace['native_window_snapshot']=lambda:dict(hwnd=77,dialog=False)
        namespace['control_action']=lambda action:False
        namespace['native_focus_text']=lambda action:'SECOND LINE'
        namespace['api']=types.SimpleNamespace(getFocusObject=lambda:None)
        spoken=[];namespace['ui']=types.SimpleNamespace(message=spoken.append)
        namespace['speech']=types.SimpleNamespace(cancelSpeech=lambda:None)
        obj._external_feedback('first',0)
        self.assertEqual(obj._diagnosticEvents[-1]['kind'],'feedback.superseded')
        obj._external_feedback('second',0)
        obj._external_feedback('second',0)
        self.assertEqual(spoken,['SECOND LINE'])
        self.assertEqual(obj._diagnosticEvents[-1]['kind'],'feedback.duplicate')

    def test_natural_speech_is_owned_by_the_latest_key_only(self):
        obj=self.subject();obj._trace_context=lambda *a,**kw:None
        obj._remember_external_key(dict(id='first',text='left'))
        obj._remember_external_key(dict(id='second',text='left'))
        obj._spoke(['CURRENT SELECTION'])
        namespace['native_window_snapshot']=lambda:dict(hwnd=77,dialog=False)
        namespace['native_focus_text']=lambda *args:self.fail('Current natural speech should suffice')
        obj._external_feedback('first',0)
        obj._external_feedback('second',0)
        self.assertEqual([e['kind'] for e in obj._diagnosticEvents][-2:],
                         ['feedback.superseded','feedback.suppressed'])
        self.assertIsNone(obj._naturalSpeechOwner)

    def test_feedback_for_unknown_or_superseded_route_never_reads_or_moves_focus(self):
        obj=self.subject();obj._latestKeyId='old'
        obj._remember_external_key(dict(id='old',text='tab',_keyChannel=True))
        obj._latestKeyId='new'
        namespace['native_window_snapshot']=lambda:self.fail('Stale feedback must not query a window')
        obj._external_feedback('old',0,True)
        obj._external_feedback('unknown',0,True)
        self.assertEqual([e['kind'] for e in obj._diagnosticEvents][-2:],
                         ['feedback.superseded','feedback.unavailable'])

    def test_control_and_bridge_speech_do_not_claim_natural_key_feedback(self):
        obj=self.subject()
        obj._remember_external_key(dict(id='key',text='right'))
        obj._controlSpeech=1;obj._spoke(['CONTROL'])
        obj._controlSpeech=0;obj._bridgeSpeech=1;obj._spoke(['BRIDGE'])
        self.assertIsNone(obj._naturalSpeechOwner)
        self.assertEqual(obj._lastNaturalSpeech,0)

    def test_tab_fallback_never_moves_focus_in_a_replacement_window(self):
        obj=self.subject();obj._trace_context=lambda *a,**kw:None
        obj._externalKeys.append(dict(id='old-tab',started=time.monotonic()-1,shortcut='tab',focus=(66,123,66)))
        namespace['native_window_snapshot']=lambda:dict(hwnd=77,dialog=False)
        namespace['control_action']=lambda action:False
        old_targets=namespace['native_tab_targets']
        self.addCleanup(lambda:namespace.__setitem__('native_tab_targets',old_targets))
        namespace['native_tab_targets']=lambda root:self.fail('Must not enumerate fallback targets in a replacement window')
        namespace['native_focus_text']=lambda action:'NEW WINDOW'
        namespace['api']=types.SimpleNamespace(getFocusObject=lambda:None)
        spoken=[];namespace['ui']=types.SimpleNamespace(message=spoken.append)
        namespace['speech']=types.SimpleNamespace(cancelSpeech=lambda:None)
        obj._external_feedback('old-tab',0)
        self.assertEqual(spoken,['NEW WINDOW'])


    def game_feedback_subject(self):
        obj=self.subject();obj._trace_context=lambda *a,**kw:None
        names=('native_window_snapshot','native_focus_text','control_action','api','ui','speech','wx','native_focus_identity','shortcut_action')
        old={name:namespace.get(name) for name in names}
        self.addCleanup(lambda:namespace.update(old))
        spoken=[];cancelled=[];scheduled=[]
        namespace['control_action']=lambda action:False
        namespace['api']=types.SimpleNamespace(getFocusObject=lambda:None)
        namespace['ui']=types.SimpleNamespace(message=spoken.append)
        namespace['speech']=types.SimpleNamespace(cancelSpeech=lambda:cancelled.append(True))
        namespace['wx']=types.SimpleNamespace(CallLater=lambda delay,func,*args:scheduled.append((delay,func,args)))
        namespace['native_focus_identity']=lambda:(77,123,88)
        namespace['native_window_snapshot']=lambda:dict(hwnd=77,kind='WTWindow',dialog=False)
        return obj,spoken,cancelled,scheduled

    def assert_natural_only(self, shortcut, native_action=None, natural=None):
        obj,spoken,cancelled,scheduled=self.game_feedback_subject()
        namespace['shortcut_action']=lambda text:native_action
        namespace['native_focus_text']=lambda *args:self.fail('No synthetic focus read')
        namespace['control_action']=lambda *args:self.fail('No unsolicited control read')
        namespace['api']=types.SimpleNamespace(getFocusObject=lambda:self.fail('No stale object fallback'))
        obj._remember_external_key(dict(id='key',text=shortcut))
        if natural:obj._spoke([natural])
        obj._external_feedback('key',0)
        self.assertEqual((spoken,cancelled,scheduled),([],[],[]))
        self.assertEqual(obj._diagnosticEvents[-1]['kind'],'feedback.passthrough')
        return obj

    def test_coordinate_custom_key_never_replaces_late_game_speech(self):
        obj=self.assert_natural_only('z')
        obj._spoke(['椰林入口 x6 y1 z0'])
        self.assertEqual(obj._lastContent,'椰林入口 x6 y1 z0')

    def test_custom_key_preserves_immediate_coordinate_speech(self):
        obj=self.assert_natural_only('z',natural='坐标 x6 y1 z0')
        self.assertEqual(obj._lastContent,'坐标 x6 y1 z0')

    def test_custom_key_never_queries_window_even_outside_game(self):
        obj,spoken,cancelled,scheduled=self.game_feedback_subject()
        namespace['shortcut_action']=lambda text:None
        namespace['native_window_snapshot']=lambda:self.fail('Custom key should not query the foreground')
        obj._remember_external_key(dict(id='z',text='z'))
        obj._external_feedback('z',0)
        self.assertIn('custom-key-natural-only',obj._diagnosticEvents[-1]['details'])
        self.assertEqual((spoken,cancelled,scheduled),([],[],[]))

    def test_game_enter_does_not_read_previous_menu_or_force_first_item(self):
        self.assert_natural_only('enter',native_action='enter')

    def test_game_space_does_not_read_unrelated_item(self):
        self.assert_natural_only('space',native_action='space')

    def test_game_arrow_does_not_interrupt_natural_speech(self):
        self.assert_natural_only('down',native_action='down',natural='高大的椰树')

    def test_game_arrow_does_not_read_stale_selection(self):
        self.assert_natural_only('right',native_action='right')

    def test_game_tab_does_not_move_focus_again(self):
        self.assert_natural_only('tab',native_action='tab')

    def test_function_key_waits_for_game_speech_without_timer(self):
        self.assert_natural_only('f2')

    def test_focus_event_delegates_to_nvda_without_an_extra_read(self):
        obj,spoken,cancelled,scheduled=self.game_feedback_subject()
        old=namespace.get('controlTypes')
        self.addCleanup(lambda:namespace.__setitem__('controlTypes',old))
        namespace['controlTypes']=types.SimpleNamespace(State=types.SimpleNamespace(PROTECTED='protected'))
        called=[]
        obj.event_gainFocus(types.SimpleNamespace(states=[]),lambda:called.append('native'))
        self.assertEqual(called,['native'])
        self.assertEqual((spoken,cancelled,scheduled),([],[],[]))

    def test_native_list_never_reads_unselected_caret(self):
        fn=next(node for node in source.body if isinstance(node,ast.FunctionDef) and node.name=='native_focus_text')
        constants={node.value for node in ast.walk(fn) if isinstance(node,ast.Constant) and isinstance(node.value,int)}
        self.assertIn(0x188,constants);self.assertNotIn(0x19F,constants)

    def test_window_switch_confirms_title_without_forced_child_read(self):
        obj,spoken,cancelled,scheduled=self.game_feedback_subject()
        old=namespace.get('USER32')
        self.addCleanup(lambda:namespace.__setitem__('USER32',old))
        namespace['USER32']=types.SimpleNamespace(GetForegroundWindow=lambda:77)
        obj._reply=lambda *args:None
        namespace['native_focus_text']=lambda *args:self.fail('No forced child read')
        obj._window_feedback(dict(id='switch'),77,'Tên cửa sổ')
        self.assertEqual(spoken,['Tên cửa sổ'])
        self.assertEqual(scheduled,[])

    def test_no_scheduled_entry_or_game_retry_path_remains(self):
        names={node.name for node in plugin.body if isinstance(node,ast.FunctionDef)}
        self.assertFalse(names.intersection({'_observe_entry_focus','_entry_focus_feedback','_game_fallback_text'}))
        heartbeat=next(node for node in plugin.body if isinstance(node,ast.FunctionDef) and node.name=='_heartbeat')
        self.assertFalse(any(isinstance(node,ast.Attribute) and node.attr in ('_focus','_external_feedback','_observe_entry_focus') for node in ast.walk(heartbeat)))

    def sample(self, item=(0,'Old item'), labels=None, identity=(77,123,88), count=1):
        return dict(identity=identity, count=count, item=item,
                    labels={91:'长生界6.02'} if labels is None else labels, title='长生界')

    def game_change_subject(self, before, after, key='z'):
        obj,spoken,cancelled,scheduled=self.game_feedback_subject()
        namespace['game_list_sample']=lambda identity, **kwargs:before
        obj._remember_external_key(dict(id='game-key',text=key))
        namespace['game_list_sample']=lambda identity, **kwargs:after
        return obj,spoken,cancelled,scheduled

    def test_changed_selected_row_skips_inventory_only_after_focus_validation(self):
        sample=next(n for n in source.body if isinstance(n,ast.FunctionDef) and n.name=='game_list_sample')
        identity=(77,os.getpid()+1,88)
        before=self.sample(identity=identity)
        def message(hwnd,msg,row,buf,timeout):
            if msg==0x189:
                ctypes.memmove(buf,ctypes.create_unicode_buffer('New'),4*ctypes.sizeof(ctypes.c_wchar))
                return 3
            return {0x18B:1,0x188:0,0x18A:3}[msg]
        def class_name(hwnd,buf,size):
            buf.value={77:'WTWindow',88:'ListBox'}[hwnd]
        api=types.SimpleNamespace(GetClassNameW=class_name,GetWindowTextW=lambda *_:0,
            GetAncestor=lambda *_:77,IsWindowVisible=lambda *_:True,GetWindowLongW=lambda *_:0)
        ns=dict(namespace,USER32=api,_message=message,native_focus_identity=lambda:identity,
                native_window_snapshot=lambda **kwargs:self.fail('Unnecessary inventory'))
        exec(compile(ast.Module(body=[sample],type_ignores=[]),'<sample>','exec'),ns)
        self.assertEqual(ns['game_list_sample'](identity,previous=before)['item'],(0,'New'))
        self.assertIsNone(ns['game_list_sample'](identity,previous=self.sample((0,'New'),identity=identity),row_only=True))
        ns['native_focus_identity']=lambda:(77,55,33)
        self.assertIsNone(ns['game_list_sample'](identity,previous=before))

    def test_empty_game_list_only_queries_count_and_static_labels(self):
        methods=[n for n in source.body if isinstance(n,ast.FunctionDef) and n.name in
                 ('native_window_snapshot','game_list_sample')]
        reads=[];messages=[]
        def class_name(hwnd,buf,size):
            buf.value={77:'WTWindow',88:'ListBox',90:'Button',91:'Static',92:'Edit'}[hwnd]
        def enumerate_children(root,visit,data):
            for child in (88,90,91,92):
                if not visit(child,data):break
        api=types.SimpleNamespace(GetForegroundWindow=lambda:77,GetClassNameW=class_name,
            GetWindowTextW=lambda *_:0,GetAncestor=lambda *_:77,IsWindowVisible=lambda *_:True,
            GetWindowLongW=lambda *_:0,EnumChildWindows=enumerate_children)
        local=dict(namespace,USER32=api,ENUM_WND_PROC=lambda fn:fn,_ENUM_LOCK=threading.RLock(),
                   _message=lambda hwnd,msg,*a,**kw:messages.append(msg) or 0,
                   _read_win32_text=lambda hwnd,*a,**kw:reads.append(hwnd) or 'North')
        exec(compile(ast.Module(body=methods,type_ignores=[]),'<sample>','exec'),local)
        identity=(77,os.getpid()+1,88)
        local['native_focus_identity']=lambda:identity
        sample=local['game_list_sample'](identity)
        self.assertEqual((messages,reads,sample['labels']),([0x18B],[91],{91:'North'}))
        local['native_window_snapshot']=lambda **kw:dict(limited=True)
        self.assertIsNone(local['game_list_sample'](identity))

    def test_quiet_empty_list_backs_off_but_still_covers_delayed_content(self):
        before=self.sample(None,count=0)
        obj,spoken,cancelled,scheduled=self.game_change_subject(before,before,'w')
        obj._external_feedback('game-key',0)
        delays=[]
        while scheduled:
            delay,func,args=scheduled.pop()
            delays.append(delay)
            func(*args)
        self.assertEqual(delays,[50]*2+[100]*6+[200]*9)
        self.assertEqual(sum(delays),2500)
        self.assertEqual((spoken,cancelled),([],[]))

    def test_late_change_in_empty_list_can_still_speak(self):
        before=self.sample(None,count=0)
        obj,spoken,cancelled,scheduled=self.game_change_subject(before,before,'w')
        obj._external_feedback('game-key',0)
        for _ in range(12):
            delay,func,args=scheduled.pop()
            func(*args)
        namespace['game_list_sample']=lambda identity, **kwargs:self.sample((0,'New item'))
        delay,func,args=scheduled.pop()
        func(*args)
        self.assertEqual((spoken,cancelled,scheduled),(['New item'],[],[]))

    def test_selected_game_item_changed_reads_new_content_without_cancel(self):
        obj,spoken,cancelled,scheduled=self.game_change_subject(self.sample(),self.sample((1,'读取游戏'),count=2),'down')
        obj._external_feedback('game-key',0)
        self.assertEqual(spoken,['读取游戏'])
        self.assertEqual((cancelled,scheduled),([],[]))

    def test_z_can_read_changed_unselected_single_row_without_calling_it_first_item(self):
        obj,spoken,cancelled,scheduled=self.game_change_subject(self.sample((-1,'Old location')),self.sample((-1,'坐标 x6 y1 z0')))
        obj._external_feedback('game-key',0)
        self.assertEqual(spoken,['坐标 x6 y1 z0'])
        self.assertEqual(cancelled,[])

    def test_z_can_read_one_changed_static_label_not_title(self):
        obj,spoken,cancelled,scheduled=self.game_change_subject(
            self.sample(None,{91:'长生界6.02',92:'old'}),self.sample(None,{91:'长生界6.02',92:'坐标 x6 y1 z0'}))
        obj._external_feedback('game-key',0)
        delay,fn,args=scheduled.pop()
        self.assertEqual(delay,60)
        fn(*args)
        self.assertEqual(spoken,['坐标 x6 y1 z0'])
        self.assertEqual(cancelled,[])

    def test_no_changed_content_means_no_old_menu_or_title_and_bounded_wait(self):
        before=self.sample()
        obj,spoken,cancelled,scheduled=self.game_change_subject(before,before,'enter')
        obj._external_feedback('game-key',0)
        self.assertEqual(spoken,[]);self.assertEqual(len(scheduled),1)
        delays=[]
        while scheduled:
            delay,func,args=scheduled.pop()
            delays.append(delay)
            func(*args)
        self.assertEqual(delays,[50]*12+[100]*7+[150]*8)
        self.assertEqual(sum(delays),2500)
        self.assertEqual((spoken,cancelled,scheduled),([],[],[]))
        self.assertIn('game-content-unchanged',obj._diagnosticEvents[-1]['details'])

    def single_item_clock(self):
        clock=types.SimpleNamespace(now=100.0)
        old=namespace['time']
        self.addCleanup(lambda:namespace.__setitem__('time',old))
        namespace['time']=types.SimpleNamespace(monotonic=lambda:clock.now,time=time.time)
        return clock

    def advance_game_observation(self, clock, scheduled, count):
        for _ in range(count):
            delay,func,args=scheduled.pop(0)
            clock.now+=delay/1000.0
            func(*args)

    def test_plain_arrows_read_single_selected_item_once_without_replaying_key(self):
        clock=self.single_item_clock()
        for arrow in ('up','down','left','right'):
            with self.subTest(arrow=arrow):
                before=self.sample((0,'唯一选项'))
                obj,spoken,cancelled,scheduled=self.game_change_subject(before,before,arrow)
                obj._external_feedback('game-key',0)
                self.advance_game_observation(clock,scheduled,9)
                self.assertEqual(spoken,[])
                self.advance_game_observation(clock,scheduled,3)
                self.assertEqual(spoken,['唯一选项'])
                self.assertTrue(any('source=game-single-selected-item' in e['details'] for e in obj._diagnosticEvents))
                while scheduled:self.advance_game_observation(clock,scheduled,1)
                self.assertEqual((spoken,cancelled),(['唯一选项'],[]))
                self.assertEqual(obj._diagnosticEvents[-1]['kind'],'feedback.complete')

    def test_single_item_reread_rejects_other_shortcuts_unselected_rows_and_banners(self):
        clock=self.single_item_clock()
        cases=[('enter',self.sample()),('z',self.sample()),('control+up',self.sample()),
               ('left',self.sample((-1,'Old item'))),('right',self.sample(count=2)),
               ('up',self.sample((0,'长生界6.02'))),('down',self.sample((0,'danh sách')))]
        for key,before in cases:
            with self.subTest(key=key,item=before['item']):
                obj,spoken,cancelled,scheduled=self.game_change_subject(before,before,key)
                obj._external_feedback('game-key',0)
                while scheduled:self.advance_game_observation(clock,scheduled,1)
                self.assertEqual((spoken,cancelled),([],[]))

    def test_single_item_reread_prefers_real_change_and_natural_speech(self):
        clock=self.single_item_clock()
        for natural in (False,True):
            before=self.sample()
            obj,spoken,cancelled,scheduled=self.game_change_subject(before,before,'down')
            obj._external_feedback('game-key',0)
            self.advance_game_observation(clock,scheduled,3)
            if natural:obj._spoke(['Natural speech'])
            else:namespace['game_list_sample']=lambda identity, **kwargs:self.sample((0,'New item'))
            self.advance_game_observation(clock,scheduled,1)
            self.assertEqual((spoken,cancelled,scheduled),([] if natural else ['New item'],[],[]))

    def test_single_item_reread_does_not_hide_late_real_content_change(self):
        clock=self.single_item_clock()
        before=self.sample()
        obj,spoken,cancelled,scheduled=self.game_change_subject(before,before,'right')
        obj._external_feedback('game-key',0)
        self.advance_game_observation(clock,scheduled,12)
        self.assertEqual(spoken,['Old item'])
        namespace['game_list_sample']=lambda identity, **kwargs:self.sample((0,'Late new item'))
        self.advance_game_observation(clock,scheduled,1)
        self.assertEqual((spoken,cancelled,scheduled),(['Old item','Late new item'],[],[]))

    def test_single_item_reread_stops_on_protected_focus_or_new_key(self):
        clock=self.single_item_clock()
        for protected in (True,False):
            before=self.sample()
            obj,spoken,cancelled,scheduled=self.game_change_subject(before,before,'up')
            obj._external_feedback('game-key',0)
            self.advance_game_observation(clock,scheduled,3)
            if protected:obj._protected_focus=lambda:True
            else:obj._remember_external_key(dict(id='new',text='left'))
            self.advance_game_observation(clock,scheduled,1)
            self.assertEqual((spoken,cancelled,scheduled),([],[],[]))

    def test_transient_unavailable_sample_waits_and_reads_when_list_recovers(self):
        before=self.sample((0,'Old item'))
        obj,spoken,cancelled,scheduled=self.game_change_subject(before,None,'down')
        obj._external_feedback('game-key',0)
        self.assertEqual(spoken,[]);self.assertEqual(len(scheduled),1)
        delay,func,args=scheduled.pop()
        self.assertEqual(delay,50)
        namespace['game_list_sample']=lambda identity, **kwargs:self.sample((0,'New item'))
        func(*args)
        self.assertEqual((spoken,cancelled,scheduled),(['New item'],[],[]))

    def test_slow_custom_key_waits_beyond_old_cutoff_and_reads_coordinates(self):
        before=self.sample(None,count=0)
        obj,spoken,cancelled,scheduled=self.game_change_subject(before,before,'z')
        obj._external_feedback('game-key',0)
        for _ in range(5):
            delay,func,args=scheduled.pop()
            func(*args)
        self.assertEqual(spoken,[])
        namespace['game_list_sample']=lambda identity, **kwargs:self.sample((0,'坐标 x6 y1 z0'),count=1)
        delay,func,args=scheduled.pop();func(*args)
        self.assertEqual((spoken,cancelled,scheduled),(['坐标 x6 y1 z0'],[],[]))

    def test_same_coordinate_after_transient_clear_still_speaks(self):
        before=self.sample((0,'坐标 x6 y1 z0'),count=1)
        obj,spoken,cancelled,scheduled=self.game_change_subject(before,self.sample(None,count=0),'z')
        obj._external_feedback('game-key',0)
        self.assertEqual(spoken,[]);self.assertEqual(len(scheduled),1)
        namespace['game_list_sample']=lambda identity, **kwargs:self.sample((0,'坐标 x6 y1 z0'),count=1)
        delay,func,args=scheduled.pop();func(*args)
        self.assertEqual((spoken,cancelled,scheduled),(['坐标 x6 y1 z0'],[],[]))

    def test_late_changed_row_reads_once_without_replaying_key(self):
        before=self.sample()
        obj,spoken,cancelled,scheduled=self.game_change_subject(before,before,'down')
        obj._external_feedback('game-key',0)
        namespace['game_list_sample']=lambda identity, **kwargs:self.sample((0,'New item'))
        delay,func,args=scheduled.pop();func(*args)
        self.assertEqual((spoken,cancelled,scheduled),(['New item'],[],[]))

    def test_preparation_mailbox_preserves_previous_key_and_existing_natural_speech(self):
        obj,spoken,cancelled,scheduled=self.game_feedback_subject()
        obj._foreign_foreground=lambda:True
        obj._latestKeyId='previous'
        obj._diagnosticEnabled=False
        obj._seen=deque(maxlen=128)
        obj._keyStop=types.SimpleNamespace(is_set=lambda:False,
            wait=lambda delay:setattr(obj._keyStop,'is_set',lambda:True))
        namespace['game_list_sample']=lambda identity,**kwargs:self.sample()
        with tempfile.TemporaryDirectory() as path:
            obj._config=path
            file=Path(path)/'winlator-key-command.json'
            request=dict(version=1,id='abc',session=obj._session,created=time.time(),action='game_prepare',text='')
            file.write_text(json.dumps(request))
            obj._key_loop()
            self.assertFalse(list(Path(path).iterdir()))
            self.assertEqual(obj.saved[-1][1]['effect'],'prepared')
            self.assertEqual(obj._latestKeyId,'previous')
            obj._spoke(['Game speech'])
            obj._execute(dict(id='feed',action='external_feedback',text='swipe:abc:key:0'))
            namespace['game_list_sample']=lambda identity,**kwargs:self.sample((0,'Already spoken'))
            delay,fn,args=scheduled.pop();fn(*args)
            self.assertFalse(spoken or cancelled or scheduled or obj._diagnosticEvents)
            self.assertEqual(obj._lastContent,'Game speech')

    def test_shared_swipe_slot_is_read_only_until_delivery_and_removed_on_exit(self):
        obj,spoken,cancelled,scheduled=self.game_feedback_subject()
        obj._foreign_foreground=lambda:True
        obj._latestKeyId='previous'
        obj._diagnosticEnabled=False
        obj._seen=deque(maxlen=256)
        token=b'01234567-89ab-cdef-0123-456789abcdef'
        namespace['game_list_sample']=lambda identity,**kwargs:self.sample()
        with tempfile.TemporaryDirectory() as path:
            obj._config=path
            page=Path(path)/('winlator-swipe-'+obj._session+'.bin')
            ticks=[]
            def tick(delay):
                ticks.append(delay)
                with page.open('r+b',buffering=0) as stream:
                    if len(ticks)==1:
                        stream.write(token+b'x'*36)
                    elif len(ticks)==2:
                        self.assertFalse(obj._preparedSwipes)
                        stream.write(token*2)
                    else:
                        stream.seek(80)
                        self.assertEqual(stream.read(74),(b'1'+token)*2)
                        self.assertEqual(len(obj._preparedSwipes),1)
            obj._keyStop=types.SimpleNamespace(is_set=lambda:len(ticks)==4,wait=tick)
            obj._key_loop()
            self.assertFalse(page.exists())
            self.assertFalse(obj._externalKeys or spoken or scheduled or cancelled or obj._diagnosticEvents)
            self.assertEqual(obj._latestKeyId,'previous')
            self.assertTrue(obj._commit_swipe(token.decode(),'arrow',0))
            self.assertFalse(obj._commit_swipe(token.decode(),'arrow',0))

    def test_slot_rejects_protected_focus_and_duplicate_requests(self):
        obj,spoken,cancelled,scheduled=self.game_feedback_subject()
        obj._seen=deque(maxlen=256)
        token=b'01234567-89ab-cdef-0123-456789abcdef'
        self.assertIsNone(obj._read_swipe_slot(b'x'*72))
        request=obj._read_swipe_slot(token*2)
        self.assertIsNone(obj._read_swipe_slot(token*2))
        obj._foreign_foreground=lambda:True
        obj._protected_focus=lambda:True
        namespace['game_list_sample']=lambda *args,**kw:self.fail('protected field')
        self.assertFalse(obj._prepare_swipe(request))
        self.assertFalse(obj._preparedSwipes or obj._externalKeys or spoken or scheduled)

    def test_regular_key_invalidates_swipe_even_if_feedback_is_delayed(self):
        obj,spoken,cancelled,scheduled=self.game_feedback_subject()
        obj._foreign_foreground=lambda:True
        namespace['game_list_sample']=lambda identity,**kwargs:self.sample()
        obj._prepare_swipe(dict(id='abc',action='game_prepare',_keyChannel=True))
        with tempfile.TemporaryDirectory() as path:
            obj._config=path
            obj._seen=deque(maxlen=128)
            name='winlator-key-command.json'
            request=dict(version=1,id='def',session=obj._session,created=time.time(),action='shortcut',text='down')
            (Path(path)/name).write_text(json.dumps(request))
            obj._read_request(name)
            self.assertFalse(obj._commit_swipe('abc','key',0))
            self.assertEqual(obj._latestKeyId,'def')

    def test_swipe_only_arms_after_delivery_and_never_replays(self):
        obj,spoken,cancelled,scheduled=self.game_feedback_subject()
        obj._foreign_foreground=lambda:True
        obj._latestKeyId='previous'
        namespace['game_list_sample']=lambda identity,**kwargs:self.sample()
        for name in ('dead','abc123'):
            obj._prepare_swipe(dict(id=name,action='game_prepare',_keyChannel=True))
            self.assertEqual(obj.saved[-1][1]['effect'],'prepared')
        self.assertEqual(obj._latestKeyId,'previous')
        self.assertFalse(obj._externalKeys or scheduled or spoken or cancelled)
        for name in ('abc123','abc123','dead'):
            obj._execute(dict(id='feed',action='external_feedback',text='swipe:'+name+':arrow:60'))
        self.assertEqual(obj._latestKeyId,'abc123')
        self.assertTrue(obj._externalKeys[-1]['_arrow'])
        self.assertEqual(len(obj._externalKeys),1)
        self.assertEqual(len(scheduled),1)
        namespace['game_list_sample']=lambda identity,**kwargs:self.sample((0,'Next'))
        delay,fn,args=scheduled.pop();fn(*args)
        self.assertEqual((spoken,cancelled,scheduled),(['Next'],[],[]))

    def test_swipe_requires_live_unprotected_unchanged_game(self):
        obj,spoken,cancelled,scheduled=self.game_feedback_subject()
        obj._foreign_foreground=lambda:True
        request=dict(id='abc',action='game_prepare',_keyChannel=True)
        obj._prepare_swipe(request)
        self.assertFalse(obj.saved[-1][1]['ok'])
        namespace['game_list_sample']=lambda identity,**kwargs:self.sample()
        obj._protected_focus=lambda:True
        obj._prepare_swipe(request)
        self.assertFalse(obj.saved[-1][1]['ok'])
        obj._protected_focus=lambda:False
        obj._prepare_swipe(request)
        namespace['native_focus_identity']=lambda:(77,123,89)
        self.assertFalse(obj._commit_swipe('abc','key',0))
        namespace['native_focus_identity']=lambda:(77,123,88)
        obj._preparedSwipes[-1]['started']-=2
        self.assertFalse(obj._commit_swipe('abc','key',0))
        self.assertFalse(obj._externalKeys or scheduled or spoken or cancelled)

    def test_ack_then_delivery_arms_once_and_stale_command_does_not_drop_feedback(self):
        obj,spoken,cancelled,scheduled=self.game_feedback_subject()
        namespace['game_list_sample']=lambda identity,**kw:self.sample()
        obj._latestKeyId='abc123'
        obj._reply(dict(id='abc123',action='shortcut',text='down',_keyChannel=True),True,'external')
        self.assertTrue(obj.saved[-1][1]['observeGame'])
        self.assertFalse(scheduled)
        for trigger in ('abc123','abc123','def456'):
            obj._execute(dict(id='feed',action='external_feedback',text=trigger))
        self.assertEqual(len(scheduled),1)
        self.assertEqual(obj._feedbackSerial,1)
        namespace['game_list_sample']=lambda identity,**kw:self.sample((0,'Next'))
        delay,fn,args=scheduled.pop();fn(*args)
        self.assertEqual((spoken,cancelled,scheduled),(['Next'],[],[]))

    def test_row_worker_reads_off_gui_and_delivers_once_after_confirmation(self):
        obj,spoken,cancelled,scheduled=self.game_change_subject(self.sample(),None,'right')
        obj._rowWake=threading.Event()
        obj._rowThread=obj._rowJob=None
        posted=threading.Event()
        callbacks=[];threads=[]
        def probe(identity,**kwargs):
            threads.append((threading.get_ident(),kwargs))
            return self.sample((0,'Next item'))
        def post(fn,*args):
            callbacks.append((fn,args));posted.set()
        namespace['wx'].CallAfter=post
        namespace['game_list_sample']=probe
        self.assertIsNone(obj._rowThread)
        try:
            obj._external_feedback('game-key',0,True,arm_game=True)
            self.assertTrue(posted.wait(1))
            self.assertEqual(len(threads),1)
            self.assertNotEqual(threads[0][0],threading.get_ident())
            self.assertTrue(threads[0][1]['row_only'])
            self.assertLessEqual(threads[0][1]['budget_ms'],45)
            self.assertFalse(spoken)
            fn,args=callbacks.pop();fn(*args)
            delay,timer,args=scheduled.pop();timer(*args)
            self.assertEqual((spoken,cancelled,scheduled),(['Next item'],[],[]))
            self.assertIn('rowHit=True',obj._diagnosticEvents[-1]['details'])
            self.assertNotIn('Next item',str(obj._diagnosticEvents))
        finally:
            obj._closed=True;obj._rowWake.set()
            if obj._rowThread:
                obj._rowThread.join(timeout=1)
                self.assertFalse(obj._rowThread.is_alive())

    def test_row_probe_loses_to_timer_new_key_focus_protection_and_natural_speech(self):
        for reason in ('timer','key','focus','protected','natural','closed','serial'):
            obj,spoken,cancelled,scheduled=self.game_change_subject(self.sample(),self.sample((0,'Next')),'down')
            posted=[]
            namespace['wx'].CallAfter=lambda fn,*args:posted.append((fn,args))
            obj._external_feedback('game-key',0,True,arm_game=True)
            token=obj._gameObservation
            obj._probe_game_row(token,time.monotonic()+.05)
            self.assertEqual(len(posted),1)
            if reason=='timer':
                delay,func,args=scheduled.pop();func(*args)
            elif reason=='key':
                obj._remember_external_key(dict(id='later',text='up'))
            elif reason=='focus':namespace['native_focus_identity']=lambda:(77,123,99)
            elif reason=='protected':obj._protected_focus=lambda:True
            elif reason=='natural':obj._spoke(['Natural response'])
            elif reason=='closed':obj._closed=True
            elif reason=='serial':obj._feedbackSerial+=1
            fn,args=posted.pop();fn(*args)
            self.assertEqual(spoken,['Next'] if reason=='timer' else [],reason)

    def test_row_probe_is_bounded_and_silent_keys_keep_regular_path(self):
        for key,before,expected in [('down',self.sample(),4),('z',self.sample(),0),
                                    ('up',self.sample(None,count=0),0),('up',self.sample(count=3),0)]:
            obj,spoken,cancelled,scheduled=self.game_change_subject(before,before,key)
            probes=[]
            obj._queue_row_probe=lambda token,delay:probes.append(token[2])
            obj._external_feedback('game-key',0,True,arm_game=True)
            for i in range(6):
                delay,func,args=scheduled.pop();func(*args)
            self.assertEqual(probes,list(range(expected)))
            self.assertFalse(spoken)

    def test_row_miss_keeps_fallback_and_does_not_log_when_disabled(self):
        obj,spoken,cancelled,scheduled=self.game_change_subject(self.sample(),None,'down')
        obj._diagnosticEnabled=False
        obj._diagnosticEvents.clear()
        obj._external_feedback('game-key',0,True,arm_game=True)
        token=obj._gameObservation
        obj._probe_game_row(token,time.monotonic()+.05)
        self.assertIs(token,obj._gameObservation)
        namespace['game_list_sample']=lambda identity,**kw:self.sample((0,'Fallback'))
        delay,func,args=scheduled.pop();func(*args)
        self.assertEqual((spoken,cancelled,scheduled),(['Fallback'],[],[]))
        self.assertFalse(obj._diagnosticEvents)

    def test_reorder_and_selection_within_only_wake_active_list_once(self):
        obj,spoken,cancelled,scheduled=self.game_change_subject(self.sample(),self.sample((0,'Changed')),'right')
        wake=[];delegated=[]
        namespace['wx'].CallAfter=lambda fn,*args:wake.append((fn,args))
        obj._external_feedback('game-key',0,True,arm_game=True)
        for hwnd in (888,88):
            for notify in (obj.event_selectionWithin,obj.event_reorder):
                notify(types.SimpleNamespace(windowHandle=hwnd),lambda:delegated.append(True))
            self.assertEqual(len(wake),int(hwnd==88))
        fn,args=wake.pop();fn(*args)
        delay,fn,args=scheduled.pop();fn(*args)
        self.assertEqual(len(delegated),4)
        self.assertEqual(spoken,['Changed'])

    def test_post_delivery_arms_static_event_before_first_probe(self):
        before=self.sample()
        obj,spoken,cancelled,scheduled=self.game_change_subject(before,self.sample((0,'Updated')),'right')
        obj._external_feedback('game-key',0,True,arm_game=True)
        self.assertEqual(spoken,[])
        delay,timer,args=scheduled.pop()
        self.assertLessEqual(delay,75)
        wakes=[]
        namespace['wx'].CallAfter=lambda fn,*a:wakes.append((fn,a))
        obj._game_event(types.SimpleNamespace(windowHandle=99))
        self.assertEqual(wakes,[])
        for _ in range(3):obj._game_event(types.SimpleNamespace(windowHandle=91))
        self.assertEqual(len(wakes),1)
        fn,a=wakes.pop()
        fn(*a);timer(*args)
        self.assertEqual((spoken,cancelled,scheduled),(['Updated'],[],[]))

    def test_natural_label_or_new_context_cancels_pending_duplicate(self):
        for reason in ('speech','key','protected','serial'):
            before=self.sample(None,{91:'old'})
            obj,spoken,cancelled,scheduled=self.game_change_subject(before,self.sample(None,{91:'New label'}))
            obj._external_feedback('game-key',0)
            self.assertEqual(spoken,[])
            delay,func,args=scheduled.pop()
            if reason=='speech':obj._spoke(['New label'])
            elif reason=='key':obj._latestKeyId='other';obj._remember_external_key(dict(id='next',text='up'))
            elif reason=='protected':obj._protected_focus=lambda:True
            else:obj._feedbackSerial+=1
            func(*args)
            self.assertEqual((spoken,cancelled),([],[]))

    def test_missing_snapshot_is_not_proof_of_a_cleared_row(self):
        before=self.sample()
        obj,spoken,cancelled,scheduled=self.game_change_subject(before,None,'z')
        obj._external_feedback('game-key',0)
        namespace['game_list_sample']=lambda identity,**kw:before
        delay,fn,args=scheduled.pop();fn(*args)
        self.assertEqual(spoken,[])

    def test_game_change_event_wakes_pending_sample_once_before_timer(self):
        before=self.sample()
        obj,spoken,cancelled,scheduled=self.game_change_subject(before,before,'down')
        obj._external_feedback('game-key',0)
        delay,func,args=scheduled.pop()
        namespace['game_list_sample']=lambda identity, **kwargs:self.sample((0,'New item'))
        wakes=[]
        namespace['wx'].CallAfter=lambda fn,*a:wakes.append((fn,a))
        called=[]
        obj.event_valueChange(types.SimpleNamespace(windowHandle=88),lambda:called.append(True))
        self.assertEqual(called,[True])
        self.assertEqual(len(wakes),1)
        wake,wa=wakes.pop();wake(*wa)
        func(*args)
        self.assertEqual(spoken,['New item'])
        self.assertEqual(cancelled,[])
        self.assertEqual(scheduled,[])

    def test_late_natural_speech_takes_priority_over_changed_row(self):
        before=self.sample()
        obj,spoken,cancelled,scheduled=self.game_change_subject(before,before,'down')
        obj._external_feedback('game-key',0)
        obj._spoke(['New item'])
        namespace['game_list_sample']=lambda identity, **kwargs:self.sample((0,'New item'))
        delay,func,args=scheduled.pop();func(*args)
        self.assertEqual((spoken,cancelled,scheduled),([],[],[]))

    def test_generic_role_does_not_prevent_reading_changed_row(self):
        obj,spoken,cancelled,scheduled=self.game_change_subject(self.sample(),self.sample((1,'读取游戏'),count=2),'down')
        obj._spoke(['danh sách'])
        obj._external_feedback('game-key',0)
        self.assertEqual(spoken,['读取游戏'])

    def test_game_observation_cannot_survive_new_key_or_changed_focus(self):
        for change in ('key','focus','serial'):
            before=self.sample()
            obj,spoken,cancelled,scheduled=self.game_change_subject(before,before,'down')
            obj._external_feedback('game-key',0)
            if change=='key':obj._remember_external_key(dict(id='new',text='right'))
            elif change=='focus':namespace['native_focus_identity']=lambda:(99,123,100)
            else:obj._feedbackSerial+=1
            namespace['game_list_sample']=lambda identity, **kwargs:self.fail('Superseded observation must not query list')
            delay,func,args=scheduled.pop();func(*args)
            self.assertEqual((spoken,cancelled,scheduled),([],[],[]))

    def test_game_content_change_rejects_banner_empty_and_ambiguous_labels(self):
        change=namespace['game_content_change']
        before=self.sample(None,{91:'old',92:'old2'},count=0)
        self.assertIsNone(change(before,self.sample(None,{91:'长生界6.02',92:'old2'},count=0)))
        self.assertIsNone(change(before,self.sample(None,{91:'new',92:'new2'},count=0)))
        self.assertIsNone(change(before,self.sample(None,{93:'new window label'},count=0)))
        self.assertIsNone(change(None,self.sample()))
        self.assertIsNone(change(before,self.sample((0,'New'),identity=(99,123,100))))
        self.assertIsNone(change(before,self.sample((-1,'Danh sách. Chưa chọn mục nào.'))))

    def test_close_poll_detects_same_pid_dialog_even_when_parent_stays_enabled(self):
        obj=self.subject();obj._trace_context=lambda *a,**kw:None
        tasks=[];namespace['wx']=types.SimpleNamespace(CallLater=lambda *args:tasks.append(args))
        spoken=[];obj._control_message=spoken.append
        class User32:
            def IsWindow(self,hwnd):return True
            def GetForegroundWindow(self):return 197054
            def GetWindowThreadProcessId(self,hwnd,pid):pid._obj.value=400
            def IsWindowEnabled(self,hwnd):return True
            def GetClassNameW(self,hwnd,buf,size):buf.value='#32770'
            def GetWindow(self,hwnd,cmd):return 0
        namespace['USER32']=User32()
        obj._close_poll('close-confirm',65866,400,0)
        self.assertEqual(spoken,[])
        self.assertTrue(any(e['kind']=='window.close.result' and 'state=confirmation' in e['details'] for e in obj._diagnosticEvents))
        self.assertTrue(tasks and tasks[0][0]==120)

    def test_close_poll_restores_launcher_when_wine_leaves_foreground_empty(self):
        obj=self.subject();obj._trace_context=lambda *a,**kw:None
        spoken=[];obj._control_message=spoken.append
        restored=[]
        obj._restore_launcher_if_orphaned=lambda announce=True:(restored.append(announce) or True)
        old_focus_text=namespace.get('native_focus_text')
        namespace['native_focus_text']=lambda *a:'Máy tính (Trình quản lý tệp). Mục 1.'
        try:
            class User32:
                def IsWindow(self,hwnd):return False
                def GetForegroundWindow(self):return 0
                def GetWindowThreadProcessId(self,hwnd,pid):pid._obj.value=0
            namespace['USER32']=User32()
            obj._close_poll('close-orphan',65866,400,0)
            self.assertEqual(restored,[False])
            self.assertEqual(spoken,['Đã đóng cửa sổ. Màn hình chính. Máy tính (Trình quản lý tệp). Mục 1.'])
        finally:
            if old_focus_text is not None:namespace['native_focus_text']=old_focus_text

    def test_foreign_foreground_exempts_launcher_window(self):
        obj=self.subject()
        class User32:
            def GetForegroundWindow(self):return 65636
            def GetClassNameW(self,hwnd,buf,size):buf.value='WL-LauncherWnd'
            def GetWindowThreadProcessId(self,hwnd,pid):pid._obj.value=os.getpid()+10
        namespace['USER32']=User32()
        self.assertFalse(obj._foreign_foreground())

    def test_shell_surface_recovers_launcher_without_sending_keys(self):
        obj = self.subject()
        class User32:
            fg = 99
            classes = {99: 'Shell_TrayWnd', 20: 'WL-LauncherWnd', 30: '#32770'}
            def GetForegroundWindow(self): return self.fg
            def GetClassNameW(self, hwnd, buf, size): buf.value = self.classes.get(hwnd, '')
            def GetWindowThreadProcessId(self, hwnd, pid):
                if pid is not None: pid._obj.value = os.getpid() + 1
                return 1
            def FindWindowW(self, cls, name): return 20
            def IsWindow(self, hwnd): return bool(hwnd)
            def IsWindowEnabled(self, hwnd): return True
            def IsWindowVisible(self, hwnd): return True
            def GetDlgItem(self, hwnd, child): return 101
        user = User32()
        calls = []
        def activate(hwnd):
            calls.append(hwnd)
            user.fg = hwnd
            return True
        with patch.dict(namespace, USER32=user, runtime_windows=lambda: [(20, 'Màn hình chính', 'WL-LauncherWnd')],
                        activate_window=activate, native_focus_identity=lambda: (user.fg, 123, 101)):
            self.assertTrue(namespace['foreground_is_orphaned'](99))
            self.assertFalse(obj._foreign_foreground())
            self.assertTrue(obj._restore_launcher_if_orphaned(announce=False))
            self.assertEqual(calls, [20])
            user.fg = 30
            self.assertFalse(obj._restore_launcher_if_orphaned(announce=False))
            self.assertEqual(calls, [20])
            user.fg = 99
            with patch.dict(namespace, runtime_windows=lambda: [(20, 'Home', 'WL-LauncherWnd'), (30, 'Confirm', '#32770')]):
                self.assertFalse(obj._restore_launcher_if_orphaned(announce=False))
            self.assertEqual(calls, [20])
            with patch.dict(namespace, activate_window=lambda hwnd: False):
                self.assertFalse(obj._restore_launcher_if_orphaned(announce=False))

    def test_desktop_unavailable_retains_explicit_wine_explanation(self):
        class User32:
            def FindWindowW(self, cls, name): return 0
        spoken = []
        with patch.dict(namespace, USER32=User32(), _launch_winlator_exe=lambda *a, **kw: False,
                        ui=types.SimpleNamespace(message=spoken.append)):
            self.assertEqual(namespace['shell_action']('desktop'), 'unavailable')
        self.assertIn('chưa cung cấp màn hình nền', spoken[0])
        self.assertIn('danh sách cửa sổ', spoken[0])

    def test_close_dialog_feedback_does_not_read_a_replaced_dialog(self):
        obj = self.subject()
        class User32:
            fg = 20
            valid = True
            pid = 400
            def GetForegroundWindow(self): return self.fg
            def IsWindow(self, hwnd): return self.valid
            def GetWindowThreadProcessId(self, hwnd, pid): pid._obj.value = self.pid
        user = User32()
        calls = []
        obj._closeWatchId = 'close'
        obj._feedbackSerial = 3
        obj._external_feedback = lambda *args: calls.append(args)
        with patch.dict(namespace, USER32=user):
            obj._close_dialog_feedback('close', 3, 20, 400)
            self.assertEqual(calls, [('close', 3)])
            user.fg = 99
            obj._close_dialog_feedback('close', 3, 20, 400)
            user.fg = 20
            user.valid = False
            obj._close_dialog_feedback('close', 3, 20, 400)
            user.valid = True
            user.pid = 401
            obj._close_dialog_feedback('close', 3, 20, 400)
            obj._close_dialog_feedback('old', 3, 20, 401)
        self.assertEqual(calls, [('close', 3)])

    def test_missing_launcher_launches_once_per_recovery_interval(self):
        obj = self.subject()
        class User32:
            def GetForegroundWindow(self): return 99
            def GetClassNameW(self, hwnd, buf, size): buf.value = 'Shell_TrayWnd'
            def FindWindowW(self, cls, name): return 0
        calls = []
        with patch.dict(namespace, USER32=User32(), runtime_windows=lambda: [],
                        _launch_winlator_exe=lambda path: calls.append(path) or True):
            self.assertFalse(obj._restore_launcher_if_orphaned(announce=False))
            self.assertFalse(obj._restore_launcher_if_orphaned(announce=False))
        self.assertEqual(len(calls), 1)
        self.assertTrue(calls[0].endswith('winlator-launcher.exe'))
        self.assertTrue(obj._launcherLaunchPending)

    def test_shell_feedback_distinguishes_home_start_and_run_and_verifies_list_focus(self):
        class User32:
            cls = 'WL-LauncherWnd'
            title = 'Màn hình chính'
            def GetForegroundWindow(self): return 20
            def GetClassNameW(self, hwnd, buf, size): buf.value = self.cls
            def GetWindowTextW(self, hwnd, buf, size): buf.value = self.title
            def GetDlgItem(self, hwnd, child): return 101
        user = User32()
        focus = [101]
        with patch.dict(namespace, USER32=user, native_focus_identity=lambda: (20, 123, focus[0]),
                        native_menu_text=lambda: 'unrelated menu'):
            check = namespace['shell_feedback_text']
            self.assertEqual(check('desktop'), 'Màn hình chính.')
            self.assertIsNone(check('start_menu'))
            self.assertIsNone(check('win_run'))
            focus[0] = 0
            self.assertIsNone(check('desktop'))
            focus[0] = 101
            user.title = 'Chương trình — Màn hình chính'
            self.assertEqual(check('start_menu'), 'Chương trình.')
            self.assertIsNone(check('desktop'))
            user.cls = 'WL-RunDlgWnd'
            self.assertEqual(check('win_run'), 'Hộp thoại Chạy lệnh.')
            self.assertIsNone(check('desktop'))
            user.cls = 'OtherApp'
            self.assertIsNone(check('start_menu'))

    def test_launcher_placeholder_is_removed_only_for_our_focused_list(self):
        obj = self.subject()
        class User32:
            cls = 'WL-LauncherWnd'
            def GetForegroundWindow(self): return 20
            def GetClassNameW(self, hwnd, buf, size): buf.value = self.cls
            def GetDlgItem(self, hwnd, child): return 101
        user = User32()
        obj._launcherDirectUntil = time.monotonic() + 1
        with patch.dict(namespace, USER32=user, native_focus_identity=lambda: (20, 123, 101)):
            sequence = ['không xác định']
            obj._spoke(sequence)
            self.assertEqual(sequence, [])
            user.cls = 'OtherApp'
            sequence = ['không xác định']
            obj._spoke(sequence)
            self.assertEqual(sequence, ['không xác định'])

if __name__ == '__main__':
    unittest.main()
