#!/usr/bin/env python3
# SPDX-License-Identifier: MIT
"""Integration unit tests for runtime-nvda/winlatorStartup.py (Section 3.2) without Wine/NVDA."""
import ast
from collections import deque
import ctypes
from ctypes import wintypes
import importlib
import json
from pathlib import Path
import re
import threading
import time
import types
import unittest

from nvda_focus_speech import FocusSyncCoordinator, SpeechCoordinator
from nvda_native_overlay import BrowseModeNavigator, BrowseNavResult, UIAConfigGuard
from winlator_safe_query import SafeQueryExecutor, Win32ControlInfo
from nvda_object_browser import ObjectBrowser, activate_browsed_object, BM_CLICK
from test_nvda_object_browser import _FakeBrowserUser32, _FakeWindow


STARTUP_PATH = Path(__file__).with_name('winlatorStartup.py')
STARTUP_TEXT = STARTUP_PATH.read_text(encoding='utf-8')
STARTUP_AST = ast.parse(STARTUP_TEXT)


def _extract_top_level(names):
    return [
        node for node in STARTUP_AST.body
        if (isinstance(node, ast.FunctionDef) and node.name in names)
        or (isinstance(node, ast.Assign) and any(
            isinstance(t, ast.Name) and t.id in names for t in node.targets
        ))
    ]


def _extract_plugin_methods(names):
    plugin = next(
        node for node in STARTUP_AST.body
        if isinstance(node, ast.ClassDef) and node.name == 'GlobalPlugin'
    )
    return [
        node for node in plugin.body
        if isinstance(node, ast.FunctionDef) and node.name in names
    ]


class _FakeControlTypes:
    class Role:
        UNKNOWN = 'UNKNOWN'
        PANE = 'PANE'
        WINDOW = 'WINDOW'
        EDITABLETEXT = 'EDITABLETEXT'
        BUTTON = 'BUTTON'

    class State:
        INVISIBLE = 'INVISIBLE'
        PROTECTED = 'PROTECTED'
        UNAVAILABLE = 'UNAVAILABLE'


class _FakeWinlatorNativeControl:
    pass


class StartupIntegrationTests(unittest.TestCase):
    def _compile_plugin(self, extra_ns=None):
        ns = {
            'ast': ast,
            'ctypes': ctypes,
            'wintypes': wintypes,
            'deque': deque,
            'importlib': importlib,
            'json': json,
            're': re,
            'threading': threading,
            'time': time,
            'controlTypes': _FakeControlTypes,
            'WinlatorNativeControl': _FakeWinlatorNativeControl,
            'recover_legacy_text': lambda s: s,
            'native_role': lambda hwnd: 'BUTTON',
            'native_window_snapshot': lambda: {'hwnd': 100, 'kind': 'Dialog', 'dialog': False, 'controls': []},
            'native_window_text': lambda snap, include_buttons=False: '',
            'native_focus_text': lambda edit_action=None: None,
            'native_focus_identity': lambda: (100, 42, 200),
            'native_inventory': lambda root: {'controls': []},
            'native_tab_targets': lambda root: [],
            'focus_native_control': lambda *a, **kw: False,
            'shortcut_action': lambda s: s,
            'control_action': lambda *a, **kw: False,
            'dialog_brief': lambda s, *a: s,
            'game_list_sample': lambda *a, **kw: None,
            'activate_browsed_object': None,
            'execute_navigator_action': None,
            'NAV_AND_READING_ACTIONS': (),
            'api': types.SimpleNamespace(
                getFocusObject=lambda: None,
                getForegroundObject=lambda: None,
                getDesktopObject=lambda: types.SimpleNamespace(objectWithFocus=lambda: None),
            ),
            'eventHandler': types.SimpleNamespace(executeEvent=lambda *a, **kw: None),
            'speech': types.SimpleNamespace(cancelSpeech=lambda: None, speakObject=lambda *a, **kw: None),
            'ui': types.SimpleNamespace(message=lambda msg: None),
            'wx': types.SimpleNamespace(CallLater=lambda *a, **kw: None, CallAfter=lambda *a, **kw: None),
            'USER32': types.SimpleNamespace(
                GetForegroundWindow=lambda: 100,
                GetWindowThreadProcessId=lambda hwnd, pid_ptr: 1,
                GetAncestor=lambda hwnd, flag: 100,
                GetClassNameW=lambda hwnd, buf, n: 0,
                IsWindowEnabled=lambda hwnd: True,
                IsWindowVisible=lambda hwnd: True,
                GetDlgCtrlID=lambda hwnd: 1,
                GetWindowLongW=lambda hwnd, idx: 0,
            ),
        }
        if extra_ns:
            ns.update(extra_ns)
        methods = _extract_plugin_methods({
            '_target_identity',
            'chooseNVDAObjectOverlayClasses',
            'event_gainFocus',
            '_sync_focus',
            '_focus',
            '_announce_feedback',
            '_external_feedback',
            '_feedback',
            '_browse_objects',
            '_execute',
        })
        cls_node = ast.ClassDef(name='TestPlugin', bases=[], keywords=[], body=methods, decorator_list=[])
        exec(compile(ast.fix_missing_locations(ast.Module(body=[cls_node], type_ignores=[])), '<winlatorStartup>', 'exec'), ns)
        obj = ns['TestPlugin']()
        obj._closed = False
        obj._requestLock = threading.RLock()
        obj._diagnosticLock = threading.RLock()
        obj._diagnosticEvents = deque()
        obj._traces = []
        obj._trace = lambda kind, details: obj._traces.append((kind, details))
        obj._trace_context = lambda *a, **kw: None
        obj._trace_error = lambda kind, err, **kw: obj._traces.append((kind, str(err)))
        obj._replies = []
        obj._reply = lambda req, ok, effect='handled', text='': obj._replies.append((req['id'], ok, effect, text))
        obj._control_messages = []
        obj._control_message = lambda msg: obj._control_messages.append(msg)
        obj._protected_focus = lambda: False
        obj._feedbackSerial = 0
        obj._lastSpeech = 0.0
        obj._speechText = ''
        obj._lastContent = ''
        obj._lastNaturalSpeech = 0.0
        obj._naturalSpeechFocus = None
        obj._naturalSpeechOwner = None
        obj._bridgeSpeech = 0
        obj._controlSpeech = 0
        obj._externalKeys = deque(maxlen=128)
        obj._observedExternalKeys = deque(maxlen=128)
        obj._latestKeyId = None
        obj._lastDialog = None
        obj._dialogDetails = ''
        obj._registrationFailures = {}
        obj._lastRootSnapshot = None
        obj._unchangedFocus = None
        obj._unchangedCount = 0
        obj._objects = []
        obj._objectRoot = None
        obj._objectIndex = -1
        obj._wfmPending = None
        obj._touchMenu = types.SimpleNamespace(action=lambda *a: False, pendingWindow=None)
        return obj, ns

    # 1. WFM focus in native_focus_text()
    def test_wfm_focus_reads_listview_0x7e01_and_treeview_0x7e03(self):
        class FakeGUIThreadInfo:
            def __init__(self):
                self.cbSize = 0
                self.focus = 555

        dlg_calls = []

        def fake_get_class(hwnd, buf, length):
            if hwnd == 555:
                buf.value = current_focus_cls[0]
            elif hwnd == 100:
                buf.value = 'WFM-MainWnd'
            return len(buf.value)

        def fake_get_dlg_item(root, item_id):
            dlg_calls.append(item_id)
            return {0x7e02: 902, 0x7e01: 901, 0x7e03: 903}.get(item_id, 0)

        def fake_get_window_text(hwnd, buf, length):
            text_map = {
                902: 'WFM-NVDA-3',
                901: 'report.txt, 1 trên 3',
                903: 'Documents, thư mục, 2 trên 5',
            }
            buf.value = text_map.get(hwnd, '')
            return len(buf.value)

        current_focus_cls = ['SysListView32']
        fake_user32 = types.SimpleNamespace(
            GetForegroundWindow=lambda: 100,
            GetWindowThreadProcessId=lambda hwnd, p: 1,
            GetGUIThreadInfo=lambda thread, ptr: True,
            GetClassNameW=fake_get_class,
            GetAncestor=lambda hwnd, flag: 100,
            GetDlgItem=fake_get_dlg_item,
            GetWindowTextW=fake_get_window_text,
            GetWindowLongW=lambda hwnd, idx: 0,
        )
        ns = {
            'ctypes': types.SimpleNamespace(
                sizeof=lambda x: 48,
                byref=lambda x: x,
                create_unicode_buffer=lambda n: types.SimpleNamespace(value=''),
            ),
            'GUIThreadInfo': FakeGUIThreadInfo,
            'USER32': fake_user32,
            'native_menu_text': lambda: None,
            'control_family': lambda cls: 'listview' if cls == 'SysListView32' else ('treeview' if cls == 'SysTreeView32' else cls.lower()),
        }
        # Patch len() on buffer via a small subclass of str/object
        class Buf:
            def __init__(self, n):
                self.value = ''
                self._n = n
            def __len__(self):
                return self._n
        ns['ctypes'].create_unicode_buffer = lambda n: Buf(n)

        nodes = _extract_top_level({'native_focus_text'})
        exec(compile(ast.fix_missing_locations(ast.Module(body=nodes, type_ignores=[])), '<wfm>', 'exec'), ns)

        res_lv = ns['native_focus_text']()
        self.assertEqual(res_lv, 'report.txt, 1 trên 3')
        self.assertIn(0x7e01, dlg_calls)

        dlg_calls.clear()
        current_focus_cls[0] = 'SysTreeView32'
        res_tv = ns['native_focus_text']()
        self.assertEqual(res_tv, 'Documents, thư mục, 2 trên 5')
        self.assertIn(0x7e03, dlg_calls)

    # 2. Isolated optional imports
    def test_import_optional_isolates_missing_module(self):
        nodes = _extract_top_level({'_MODULE_AVAILABILITY', '_import_optional'})
        ns = {'importlib': importlib}
        exec(compile(ast.fix_missing_locations(ast.Module(body=nodes, type_ignores=[])), '<opt_import>', 'exec'), ns)

        missing = ns['_import_optional']('nonexistent_winlator_mod_xyz', ('Foo', 'Bar'))
        self.assertEqual(missing, (None, None))
        avail = ns['_MODULE_AVAILABILITY']
        self.assertFalse(avail['nonexistent_winlator_mod_xyz']['available'])
        self.assertEqual(avail['nonexistent_winlator_mod_xyz']['error'], 'ModuleNotFoundError')

        ok_vals = ns['_import_optional']('winlator_safe_query', ('SafeQueryExecutor', 'FocusToken'))
        self.assertIs(ok_vals[0], SafeQueryExecutor)
        self.assertTrue(avail['winlator_safe_query']['available'])
        self.assertIsNone(avail['winlator_safe_query']['error'])

        # Ensure all 13 optional modules in winlatorStartup.py use _import_optional
        calls = [
            node for node in ast.walk(STARTUP_AST)
            if isinstance(node, ast.Call) and isinstance(node.func, ast.Name) and node.func.id == '_import_optional'
        ]
        self.assertEqual(len(calls), 14)

    # 3. BrowseModeNavigator.navigate in _execute
    def test_execute_browse_mode_passes_focus_obj_and_reads_dataclass_attrs(self):
        spoken = []
        fake_ti = types.SimpleNamespace(
            isAlive=True,
            passThrough=False,
            nextHeading=lambda: object(),
            previousFormField=lambda: None,
        )
        fake_focus = types.SimpleNamespace(treeInterceptor=fake_ti)
        obj, _ = self._compile_plugin({
            'api': types.SimpleNamespace(getFocusObject=lambda: fake_focus),
        })
        obj._browseNav = BrowseModeNavigator()
        obj._control_message = lambda msg: spoken.append(msg)

        obj._execute({'id': 'b1', 'action': 'browse_heading_next'})
        self.assertEqual(obj._replies[-1], ('b1', True, 'ok', ''))
        self.assertEqual(spoken, [])

        obj._execute({'id': 'b2', 'action': 'browse_form_field_prev'})
        self.assertEqual(obj._replies[-1], ('b2', False, 'unavailable', ''))
        self.assertTrue(any('Không còn form_field nào trước đó' in s for s in spoken))

    def test_missing_shell_preserves_explicit_feedback_and_does_not_open_virtual_shell(self):
        spoken = []
        calls = []
        def shell_action(action):
            spoken.append(action + ': unavailable native shell')
            return 'unavailable'
        obj, _ = self._compile_plugin({
            'shell_action': shell_action,
            'native_menu_key': lambda action: False,
        })
        obj._touchMenu = types.SimpleNamespace(action=lambda *args: False)
        obj._startMenu = types.SimpleNamespace(active=False, open=lambda: calls.append('start'))
        obj._desktop = types.SimpleNamespace(active=False, open=lambda: calls.append('desktop'))
        for action in ('desktop', 'start_menu'):
            obj._execute({'id': action, 'action': action})
            self.assertEqual(obj._replies[-1], (action, True, 'unavailable', ''))
        self.assertEqual(spoken, ['desktop: unavailable native shell', 'start_menu: unavailable native shell'])
        self.assertEqual(calls, [])

    # 4. SafeQueryExecutor + UIAConfigGuard integration
    def test_safe_query_and_uia_guard_isolate_hanging_provider(self):
        class HangingProvider:
            windowHandle = 100
            windowClassName = 'HangWnd'
            appModule = types.SimpleNamespace(appName='hangapp')

            @property
            def children(self):
                time.sleep(0.25)
                return []

        fg = HangingProvider()
        user32 = _FakeBrowserUser32(root_hwnd=100)
        user32.add_window(_FakeWindow(100, class_name='Dialog'))
        user32.add_window(_FakeWindow(101, parent=100, class_name='Button', control_id=1))
        user32.GetForegroundWindow = lambda: 100
        user32.GetWindowThreadProcessId = lambda hwnd, pid_ptr: 1
        def reader(hwnd):
            return Win32ControlInfo(name='Fallback', role='button', actionable=True) if hwnd == 101 else None
        obj, _ = self._compile_plugin({
            'api': types.SimpleNamespace(
                getForegroundObject=lambda: fg,
                getFocusObject=lambda: None,
            ),
            'USER32': user32,
            'activate_browsed_object': activate_browsed_object,
        })
        sq = SafeQueryExecutor(per_query_timeout=0.05, total_budget=0.2)
        self.addCleanup(lambda: sq.shutdown(wait=False))
        guard = UIAConfigGuard(threshold=1)
        obj._safeQuery = sq
        obj._uiaGuard = guard
        obj._objectBrowser = lambda: ObjectBrowser(user32=user32, win32_reader=reader)

        # A hung provider must not suppress the real Win32 ObjectBrowser fallback.
        self.assertEqual(obj._browse_objects('inspect_controls'), 'reviewed')
        self.assertTrue(guard.is_uia_isolated('hangapp', 'HangWnd'))
        self.assertIn('Fallback', obj._control_messages[-1])
        self.assertEqual(obj._browse_objects('object_next'), 'reviewed')
        self.assertEqual(obj._browse_objects('object_activate'), 'pending')
        self.assertTrue(any(row[1] == BM_CLICK for row in user32.sent_messages))

        self.assertEqual(obj._browse_objects('inspect_controls'), 'reviewed')
        self.assertTrue(any(k == 'uia.isolated' for k, _ in obj._traces))

        # chooseNVDAObjectOverlayClasses also isolates UIA class for the same target
        class FakeUIAObject:
            role = 'UNKNOWN'
            windowHandle = 100
            windowClassName = 'HangWnd'
            appModule = types.SimpleNamespace(appName='hangapp')
            IAccessibleChildID = 0

        class UIAOverlay:
            pass

        cls_list = [UIAOverlay]
        obj.chooseNVDAObjectOverlayClasses(FakeUIAObject(), cls_list)
        self.assertNotIn(UIAOverlay, cls_list)
        self.assertIn(_FakeWinlatorNativeControl, cls_list)

    def test_inspect_controls_preserves_native_order_and_rejects_stale_activation(self):
        rows = [
            dict(hwnd=101, role='STATIC', text='Label', visible=True, enabled=True, controlId=1),
            dict(hwnd=102, role='BUTTON', text='Action', visible=True, enabled=True, controlId=1),
        ]
        obj, ns = self._compile_plugin({'native_inventory': lambda root: {'controls': rows}})
        self.assertEqual(obj._browse_objects('inspect_controls'), 'reviewed')
        self.assertIn('Label', obj._control_messages[-1])
        self.assertEqual(obj._browse_objects('object_next'), 'reviewed')
        self.assertIn('Action', obj._control_messages[-1])
        clicks = []
        ns['USER32'].PostMessageW = lambda hwnd, *args: clicks.append(hwnd) or True
        self.assertEqual(obj._browse_objects('object_activate'), 'pending')
        self.assertEqual(clicks, [102])
        ns['USER32'].GetForegroundWindow = lambda: 200
        self.assertEqual(obj._browse_objects('object_activate'), 'unavailable')
        self.assertEqual(clicks, [102])

    # 5. FocusSyncCoordinator & SpeechCoordinator integration
    def test_speech_coordinator_and_focus_sync_integration(self):
        spoken = []
        cancelled = []
        synced = []
        now = [100.0]

        fake_focus_target = object()
        obj, ns = self._compile_plugin({
            'speech': types.SimpleNamespace(
                cancelSpeech=lambda: cancelled.append(True),
                speakObject=lambda *a, **kw: None,
            ),
            'ui': types.SimpleNamespace(message=lambda msg: spoken.append(msg)),
            'eventHandler': types.SimpleNamespace(executeEvent=lambda ev, target: synced.append((ev, target))),
            'api': types.SimpleNamespace(
                getFocusObject=lambda: object(),
                getForegroundObject=lambda: None,
                getDesktopObject=lambda: types.SimpleNamespace(objectWithFocus=lambda: fake_focus_target),
            ),
            'native_focus_text': lambda edit_action=None: 'Tài liệu. Mục 1.',
            'native_focus_identity': lambda: (100, 42, 200),
        })
        sc = SpeechCoordinator(clock=lambda: now[0])
        fs = FocusSyncCoordinator(sync_delay_ms=150.0, sync_cooldown_ms=300.0, clock=lambda: now[0])
        obj._speechCoord = sc
        obj._focusSync = fs

        # Natural speech already covered the item -> _feedback suppresses duplicate supplemental speech
        sc.record_natural_speech('Tài liệu. Mục 1.', 200, owner_pid=42, timestamp=now[0])
        obj._feedback({'id': 'f1', 'action': 'down'}, started=now[0] - 0.05)
        self.assertEqual(spoken, [])

        # New supplemental text after natural window / different content -> spoken once, then deduplicated
        now[0] += 1.0
        ns['native_focus_text'] = lambda edit_action=None: 'Ảnh. Mục 2.'
        obj._feedback({'id': 'f2', 'action': 'down'}, started=now[0] - 0.05)
        self.assertEqual(spoken, ['Ảnh. Mục 2.'])
        obj._feedback({'id': 'f3', 'action': 'down'}, started=now[0] - 0.01)
        self.assertEqual(spoken, ['Ảnh. Mục 2.'])

        # _external_feedback also respects SpeechCoordinator
        obj._externalKeys.append({'id': 'ext1', 'started': now[0] - 0.01, 'shortcut': 'down'})
        obj._external_feedback('ext1', obj._feedbackSerial, require_key=True)
        self.assertEqual(spoken, ['Ảnh. Mục 2.'])
        self.assertTrue(any(k == 'feedback.suppressed' and 'speech-coordinator' in d for k, d in obj._traces))

        # FocusSyncCoordinator: mismatch must persist >= 150ms before proactive sync
        self.assertFalse(obj._sync_focus())
        self.assertEqual(synced, [])
        now[0] += 0.20
        self.assertTrue(obj._sync_focus())
        self.assertEqual(synced, [('gainFocus', fake_focus_target)])
        # Immediate second call is blocked by match/cooldown
        self.assertFalse(obj._sync_focus())
        self.assertEqual(len(synced), 1)


if __name__ == '__main__':
    unittest.main()
